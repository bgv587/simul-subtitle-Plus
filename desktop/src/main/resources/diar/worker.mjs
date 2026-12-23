// Optional diarization/voiceprint worker for SIM-Sub-Plus.
// Runs the pyannote community-1 pipeline (segmentation-3.0 + WeSpeaker ResNet34 + PLDA/VBx) through
// diarization-js and onnxruntime-node, both downloaded on demand beside this file.
import { readFileSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { createRequire } from 'node:module'
import { pathToFileURL } from 'node:url'
import { DiarizationPipeline } from './pipeline.mjs'
import { readWav } from './wav.mjs'

const require = createRequire(import.meta.url)

const command = process.argv[2]
const args = {}
for (let i = 3; i < process.argv.length; i++) {
  const a = process.argv[i]
  if (a.startsWith('--')) {
    const next = process.argv[i + 1]
    if (next !== undefined && !next.startsWith('--')) {
      args[a.slice(2)] = next
      i++
    } else {
      args[a.slice(2)] = 'true'
    }
  }
}

function progress(done, total, stage) {
  const value = total > 0 ? Math.max(0, Math.min(1000, Math.round((done / total) * 1000))) : 0
  process.stderr.write(`#progress ${value} ${stage || ''}\n`)
}

function round(value, digits) {
  return Number(value.toFixed(digits))
}

function speakerIndex(value) {
  if (typeof value === 'number' && Number.isFinite(value)) return Math.trunc(value)
  const match = /(\d+)\s*$/.exec(String(value ?? ''))
  return match ? Number(match[1]) : -1
}

async function diarize() {
  const root = args.root
  const out = args.out
  const wavPath = args.wav
  const models = join(root, 'models')
  const ort = require('onnxruntime-node')
  const { samples, sampleRate } = readWav(wavPath)
  const pipeline = await DiarizationPipeline.create({
    ort,
    segmentationModel: join(models, 'segmentation-3.0.onnx'),
    embeddingModel: join(models, 'embedding-resnet34.onnx'),
    pldaParamsJson: JSON.parse(readFileSync(join(models, 'plda-params-vbx.json'), 'utf8')),
    executionProviders: ['cpu'],
    segmentationStep: 0.1,
    embeddingExcludeOverlap: true,
    minFbankFrames: 50,
    segmentationBatchSize: 8,
    embeddingBatchSize: 8,
  })
  const ranges = {
    segmentation: [0, 0.14],
    features: [0.14, 0.18],
    embedding: [0.18, 0.94],
    clustering: [0.94, 0.97],
    reconstruction: [0.97, 0.995],
  }
  let last = -1
  let lastStage = ''
  const { result, metrics } = await pipeline.run(samples, sampleRate, {
    onProgress: p => {
      const range = ranges[p.step] || [0, 1]
      const fraction = Math.max(0, Math.min(1, Number(p.fraction) || 0))
      const value = Math.min(999, Math.max(0, Math.round((range[0] + (range[1] - range[0]) * fraction) * 1000)))
      if (value > last || p.step !== lastStage) {
        last = value
        lastStage = p.step
        progress(value, 1000, p.step)
      }
    },
  })
  const payload = {
    ok: true,
    segments: (result.segments || []).map(s => ({
      start: Number(s.start),
      end: Number(s.end),
      speaker: speakerIndex(s.speaker),
      confidence: Number(s.confidence ?? 0),
    })),
    numSpeakers: Number(result.numSpeakers) || 0,
    engine: 'pyannote-community-1',
    metrics: {
      audioDurationSec: round(metrics.audioDurationSec, 3),
      processingMs: round(metrics.totalProcessingMs, 1),
      rtf: round(metrics.rtf, 3),
      numEmbeddings: metrics.numEmbeddings,
      numVbxClusters: metrics.numVbxClusters,
    },
  }
  if (out) writeFileSync(out, JSON.stringify(payload), 'utf8')
  else process.stdout.write(JSON.stringify(payload))
}

async function embed() {
  const root = args.root
  const out = args.out
  const wavPath = args.wav
  const clipsPath = args.clips
  const models = join(root, 'models')
  const ort = require('onnxruntime-node')
  const diar = await import(pathToFileURL(join(root, 'node_modules', 'diarization-js', 'dist', 'index.js')).href)
  const model = await diar.EmbeddingModel.load(join(models, 'embedding-resnet34.onnx'), ort, {
    graphOptimizationLevel: 'all',
    intraOpNumThreads: 1,
    interOpNumThreads: 1,
  })
  const { samples, sampleRate } = readWav(wavPath)
  const clips = JSON.parse(readFileSync(clipsPath, 'utf8'))
  const requests = []
  for (let i = 0; i < clips.length; i++) {
    const clip = clips[i]
    const from = Math.max(0, Math.round((Number(clip.t0) || 0) * sampleRate))
    const to = Math.min(samples.length, Math.round((Number(clip.t1) || 0) * sampleRate))
    const slice = samples.subarray(from, to)
    if (sampleRate !== 16000 || slice.length < 8000) continue
    const fbank = diar.pyannoteFbank(slice)
    if (fbank.numFrames < 30) continue
    requests.push({ id: i, fbank: Float32Array.from(fbank.data), numFrames: fbank.numFrames })
  }
  const embeddings = await model.embedBatch(requests, { batchSize: 8 })
  const vectors = clips.map((_, i) => {
    const v = embeddings.get(i)
    return v ? Array.from(v) : null
  })
  writeFileSync(out, JSON.stringify({ ok: true, vectors }), 'utf8')
}

try {
  if (command === 'diarize') await diarize()
  else if (command === 'embed') await embed()
  else {
    process.stderr.write('unknown command: ' + command + '\n')
    process.exit(2)
  }
  process.exit(0)
} catch (error) {
  process.stderr.write((error && error.stack ? error.stack : String(error)) + '\n')
  process.exit(1)
}
