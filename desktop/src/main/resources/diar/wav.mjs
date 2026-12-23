/** Minimal 16 kHz mono PCM16 WAV reader/writer (no dependencies). */
import { closeSync, openSync, readFileSync, readSync, statSync, writeSync } from 'node:fs'

/**
 * The 44-byte canonical header for PCM16 little-endian data.
 *
 * `riffBytes` is the RIFF chunk size field, which is not always `36 + dataBytes`:
 * a file still being recorded has 0 there (and 0 in the data size), and the
 * writer patches both on close. Every header in this file comes from here.
 *
 * @param {number} channels
 * @param {number} sampleRate
 * @param {number} bits
 * @param {number} dataBytes
 * @param {number} riffBytes
 * @returns {Buffer}
 */
function pcm16Header(channels, sampleRate, bits, dataBytes, riffBytes) {
  const header = Buffer.alloc(44)
  header.write('RIFF', 0, 'ascii')
  header.writeUInt32LE(riffBytes, 4)
  header.write('WAVE', 8, 'ascii')
  header.write('fmt ', 12, 'ascii')
  header.writeUInt32LE(16, 16)
  header.writeUInt16LE(1, 20)
  header.writeUInt16LE(channels, 22)
  header.writeUInt32LE(sampleRate, 24)
  header.writeUInt32LE(sampleRate * channels * (bits / 8), 28)
  header.writeUInt16LE(channels * (bits / 8), 32)
  header.writeUInt16LE(bits, 34)
  header.write('data', 36, 'ascii')
  header.writeUInt32LE(dataBytes, 40)
  return header
}

/**
 * Random-access view of the bytes to parse.
 *
 * The clip reader works straight off a file descriptor so a long recording is
 * never loaded whole; the full reader hands over the buffer it already has.
 *
 * @param {Buffer} buf
 */
function bufferSource(buf) {
  return { size: buf.length, read: (at, length) => buf.subarray(at, at + length) }
}

/**
 * @param {number} fd
 * @param {number} size
 */
function fileSource(fd, size) {
  return {
    size,
    read: (at, length) => {
      const out = Buffer.alloc(length)
      readSync(fd, out, 0, length, at)
      return out
    },
  }
}

/**
 * Walk the RIFF chunks and return the format plus where the samples start.
 *
 * @param {{size: number, read: (at: number, length: number) => Buffer}} source
 * @returns {{format: number, channels: number, sampleRate: number, bits: number,
 *           dataOffset: number, dataSize: number}}
 */
function parseRiff(source) {
  const riff = source.read(0, 12)
  if (riff.toString('ascii', 0, 4) !== 'RIFF' || riff.toString('ascii', 8, 12) !== 'WAVE') {
    throw new Error('not a RIFF/WAVE file')
  }
  let offset = 12
  let fmt = null
  let dataOffset = -1
  let dataSize = 0
  while (offset + 8 <= source.size) {
    const chunk = source.read(offset, 8)
    const id = chunk.toString('ascii', 0, 4)
    const size = chunk.readUInt32LE(4)
    if (id === 'fmt ') {
      const body = source.read(offset + 8, 16)
      fmt = {
        format: body.readUInt16LE(0),
        channels: body.readUInt16LE(2),
        sampleRate: body.readUInt32LE(4),
        bits: body.readUInt16LE(14),
      }
    } else if (id === 'data') {
      dataOffset = offset + 8
      dataSize = size
      break
    }
    offset += 8 + size + (size % 2)
  }
  if (!fmt || dataOffset < 0) throw new Error('missing fmt or data chunk')
  if (fmt.format !== 1 || fmt.bits !== 16) throw new Error(`unsupported wav: format=${fmt.format} bits=${fmt.bits}`)
  return { ...fmt, dataOffset, dataSize }
}

/**
 * How many data bytes are really there.
 *
 * A file being recorded still says 0 in its data chunk, so the file length is the
 * only honest answer until the writer patches the header on close.
 *
 * @param {{size: number}} source
 * @param {{dataOffset: number, dataSize: number}} parsed
 * @returns {number}
 */
function usableData(source, parsed) {
  const available = Math.max(0, source.size - parsed.dataOffset)
  return parsed.dataSize > 0 && parsed.dataSize <= available ? parsed.dataSize : available
}

/**
 * Read just the requested time span of a WAV file and return a self-contained WAV.
 * Works while the meeting is still being recorded (the data chunk size is then
 * still zero in the header, so the file length is used instead).
 *
 * @param {string} path
 * @param {number} start seconds
 * @param {number} end seconds
 * @returns {{buffer: Buffer, seconds: number}}
 */
export function readWavClip(path, start, end) {
  const fd = openSync(path, 'r')
  try {
    const source = fileSource(fd, statSync(path).size)
    const wav = parseRiff(source)
    const bytesPerFrame = wav.channels * 2
    const totalFrames = Math.floor(usableData(source, wav) / bytesPerFrame)
    const from = Math.max(0, Math.min(totalFrames, Math.round(start * wav.sampleRate)))
    const to = Math.max(from, Math.min(totalFrames, Math.round(end * wav.sampleRate)))
    const bytes = (to - from) * bytesPerFrame
    const data = Buffer.alloc(bytes)
    if (bytes > 0) readSync(fd, data, 0, bytes, wav.dataOffset + from * bytesPerFrame)
    return {
      buffer: Buffer.concat([pcm16Header(wav.channels, wav.sampleRate, wav.bits, bytes, 36 + bytes), data]),
      seconds: (to - from) / wav.sampleRate,
    }
  } finally {
    closeSync(fd)
  }
}

/** @param {string} path @returns {{samples: Float32Array, sampleRate: number}} */
export function readWav(path) {
  const source = bufferSource(readFileSync(path))
  const wav = parseRiff(source)
  const usable = usableData(source, wav)
  const frames = Math.floor(usable / 2 / wav.channels)
  const data = source.read(wav.dataOffset, frames * 2 * wav.channels)
  const samples = new Float32Array(frames)
  for (let i = 0; i < frames; i++) {
    let sum = 0
    for (let c = 0; c < wav.channels; c++) sum += data.readInt16LE((i * wav.channels + c) * 2)
    samples[i] = sum / wav.channels / 32768
  }
  return { samples, sampleRate: wav.sampleRate }
}

/** Streaming 16 kHz mono PCM16 WAV writer that patches its header on close. */
export class WavWriter {
  /** @param {string} path */
  constructor(path) {
    this.path = path
    this.fd = openSync(path, 'w')
    this.bytes = 0
    // Sizes stay 0 until close(): a header that claims a length the file does not
    // have yet is the one thing a reader cannot recover from.
    writeSync(this.fd, pcm16Header(1, 16000, 16, 0, 0))
  }

  /** @param {Float32Array} samples */
  write(samples) {
    const buf = Buffer.allocUnsafe(samples.length * 2)
    for (let i = 0; i < samples.length; i++) {
      const v = Math.max(-1, Math.min(1, samples[i]))
      buf.writeInt16LE(Math.round(v * 32767), i * 2)
    }
    writeSync(this.fd, buf)
    this.bytes += buf.length
  }

  close() {
    if (this.fd === null) return
    const header = Buffer.alloc(8)
    header.writeUInt32LE(36 + this.bytes, 0)
    header.writeUInt32LE(this.bytes, 4)
    writeSync(this.fd, header, 0, 4, 4)
    writeSync(this.fd, header, 4, 4, 40)
    closeSync(this.fd)
    this.fd = null
  }
}
