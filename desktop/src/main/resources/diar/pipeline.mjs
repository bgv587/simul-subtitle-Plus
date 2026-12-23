// Adapted from diarization-js 0.1.0 dist/pipeline.js (Apache-2.0). Changes:
// use our optimized centroid-linkage AHC, expose its progress inside the
// clustering range, and emit reconstruction completion. Keep the rest in sync
// with the pinned dependency when it is upgraded.
import { centroidLinkageCluster } from './fast-ahc.mjs'

const packageEntry = import.meta.resolve('diarization-js')
const dependencyFile = name => new URL(`./${name}`, packageEntry).href
const { pyannoteFbank } = await import(dependencyFile('audio/fbank.js'))
const { resampleLinear } = await import(dependencyFile('audio/resample.js'))
const { loadPldaParams, pldaApply } = await import(dependencyFile('clustering/plda.js'))
const { clusterVbx } = await import(dependencyFile('clustering/vbx.js'))
const { l2NormalizeRows, mat } = await import(dependencyFile('math/linalg.js'))
const { EmbeddingModel } = await import(dependencyFile('models/embedding.js'))
const { SegmentationModel } = await import(dependencyFile('models/segmentation.js'))
const { speakerCount } = await import(dependencyFile('post/aggregate.js'))
const { applyClustering, binaryToSegments, toDiarization } = await import(dependencyFile('post/reconstruct.js'))
export class DiarizationPipeline {
  segmentation
  embedding
  plda
  cfg
  constructor(segmentation, embedding, plda, cfg) {
    this.segmentation = segmentation
    this.embedding = embedding
    this.plda = plda
    this.cfg = cfg
  }
  static async create(config) {
    const sessionOptions = config.executionProviders
      ? { executionProviders: config.executionProviders, graphOptimizationLevel: 'all' }
      : undefined
    // Sequential, not Promise.all: the WebGPU EP throws "another WebGPU EP
    // inference session is being created" if two sessions init concurrently.
    const segmentation = await SegmentationModel.load(config.segmentationModel, config.ort, sessionOptions)
    const embedding = await EmbeddingModel.load(config.embeddingModel, config.ort, sessionOptions)
    const plda = loadPldaParams(config.pldaParamsJson)
    return new DiarizationPipeline(segmentation, embedding, plda, {
      // 0.2 = each second of audio processed by 5 overlapping windows instead
      // of 10. ~2× faster than pyannote's 0.1 default with ~1 pt DER drift on
      // single-speaker boundaries. Override to 0.1 for max accuracy.
      segmentationStep: config.segmentationStep ?? 0.2,
      windowSec: config.windowSec ?? 10.0,
      sampleRate: config.sampleRate ?? 16000,
      // false = use ALL frames where the local speaker is active, including
      // those where another speaker also speaks. true (pyannote default) is
      // higher-quality on overlapping speech but costs an extra mask pass +
      // a fallback path when too few frames remain. Empirically the speed
      // win on the embedding stage is ~10-15 % with ~+0.5-1 pt DER drift.
      embeddingExcludeOverlap: config.embeddingExcludeOverlap ?? false,
      ahcThreshold: config.ahcThreshold ?? 0.6,
      vbxFa: config.vbxFa ?? 0.07,
      vbxFb: config.vbxFb ?? 0.8,
      vbxMaxIters: config.vbxMaxIters ?? 20,
      minDurationOff: config.minDurationOff ?? 0.0,
      minDurationOn: config.minDurationOn ?? 0.0,
      // 100 frames = 1 s of speaker-active audio at the 10 ms hop. Below
      // this we drop the turn entirely (no embedding extracted) — embeddings
      // on <1 s windows are noisy and rarely cluster cleanly anyway. Costs
      // a handful of true short turns but saves 10-15 % of embedding work.
      minFbankFrames: config.minFbankFrames ?? 100,
      // GPU underutilization is the main loss at small batches; saturate the
      // queue so each kernel launch carries enough work to amortize overhead.
      // Empirically these don't hit memory limits on a 16 GB unified-memory
      // M-series; tune down if you target weaker WebGPU devices.
      embeddingBatchSize: config.embeddingBatchSize ?? 64,
      segmentationBatchSize: config.segmentationBatchSize ?? 32,
      batchYieldMs: config.batchYieldMs ?? 0,
    })
  }
  async run(waveform, sourceSampleRate, options = {}) {
    const t0 = performance.now()
    const cfg = this.cfg
    const onProgress = options.onProgress
    const audio =
      sourceSampleRate === cfg.sampleRate ? waveform : resampleLinear(waveform, sourceSampleRate, cfg.sampleRate)
    onProgress?.({ step: 'segmentation', current: 0, total: 0, fraction: 0 })
    // 1. Segmentation
    const tSeg0 = performance.now()
    const seg = await this.segmentation.run(audio, {
      windowSec: cfg.windowSec,
      stepRatio: cfg.segmentationStep,
      sampleRate: cfg.sampleRate,
      batchSize: cfg.segmentationBatchSize,
      batchYieldMs: cfg.batchYieldMs,
      onProgress: (current, total) =>
        onProgress?.({
          step: 'segmentation',
          current,
          total,
          fraction: total > 0 ? current / total : 0,
        }),
    })
    const tSeg1 = performance.now()
    // 2. Build fbank crops per (chunk, local_speaker)
    const tFbk0 = performance.now()
    const numEmbeddings = seg.numChunks * seg.numLocalSpeakers
    const requests = []
    onProgress?.({ step: 'features', current: 0, total: seg.numChunks, fraction: 0 })
    const featureProgressEvery = Math.max(1, Math.floor(seg.numChunks / 100))
    const segFrameDur = cfg.windowSec / seg.numFrames
    const fbankFrameDur = 0.01
    const fbankPerSegFrame = segFrameDur / fbankFrameDur
    for (let c = 0; c < seg.numChunks; c++) {
      const audioStart = Math.round(seg.chunkStarts[c] * cfg.sampleRate)
      const audioEnd = Math.min(audioStart + seg.windowSamples, audio.length)
      const chunkAudio = audio.subarray(audioStart, audioEnd)
      let chunkBuf = chunkAudio
      if (chunkAudio.length < seg.windowSamples) {
        chunkBuf = new Float32Array(seg.windowSamples)
        chunkBuf.set(chunkAudio)
      }
      const fbank = pyannoteFbank(chunkBuf)
      const fbankFrames = fbank.numFrames
      for (let lk = 0; lk < seg.numLocalSpeakers; lk++) {
        const mask = new Uint8Array(fbankFrames)
        let nActive = 0
        for (let ff = 0; ff < fbankFrames; ff++) {
          const segF = Math.min(seg.numFrames - 1, Math.floor(ff / fbankPerSegFrame))
          const ownActive = seg.data[(c * seg.numFrames + segF) * seg.numLocalSpeakers + lk]
          if (!ownActive) continue
          if (cfg.embeddingExcludeOverlap) {
            let overlap = false
            for (let other = 0; other < seg.numLocalSpeakers; other++) {
              if (other === lk) continue
              if (seg.data[(c * seg.numFrames + segF) * seg.numLocalSpeakers + other]) {
                overlap = true
                break
              }
            }
            if (overlap) continue
          }
          mask[ff] = 1
          nActive++
        }
        if (nActive < cfg.minFbankFrames && cfg.embeddingExcludeOverlap) {
          // Fall back: include overlap frames if exclude_overlap dropped too many
          mask.fill(0)
          nActive = 0
          for (let ff = 0; ff < fbankFrames; ff++) {
            const segF = Math.min(seg.numFrames - 1, Math.floor(ff / fbankPerSegFrame))
            if (seg.data[(c * seg.numFrames + segF) * seg.numLocalSpeakers + lk]) {
              mask[ff] = 1
              nActive++
            }
          }
        }
        if (nActive < cfg.minFbankFrames) continue
        const filtered = new Float64Array(nActive * 80)
        let writeIdx = 0
        for (let ff = 0; ff < fbankFrames; ff++) {
          if (!mask[ff]) continue
          for (let bin = 0; bin < 80; bin++) {
            filtered[writeIdx * 80 + bin] = fbank.data[ff * 80 + bin]
          }
          writeIdx++
        }
        requests.push({ id: c * seg.numLocalSpeakers + lk, fbank: filtered, numFrames: nActive })
      }
      if ((c + 1) % featureProgressEvery === 0 || c + 1 === seg.numChunks) {
        onProgress?.({
          step: 'features',
          current: c + 1,
          total: seg.numChunks,
          fraction: seg.numChunks > 0 ? (c + 1) / seg.numChunks : 1,
        })
      }
    }
    const tFbk1 = performance.now()
    // 3. Batched embedding inference
    onProgress?.({ step: 'embedding', current: 0, total: requests.length, fraction: 0 })
    const tEmb0 = performance.now()
    const embMap = await this.embedding.embedBatch(requests, {
      batchSize: cfg.embeddingBatchSize,
      batchYieldMs: cfg.batchYieldMs,
      onProgress: (current, total) =>
        onProgress?.({
          step: 'embedding',
          current,
          total,
          fraction: total > 0 ? current / total : 0,
        }),
    })
    const tEmb1 = performance.now()
    const embeddings = new Float32Array(numEmbeddings * 256)
    const isActive = new Uint8Array(numEmbeddings)
    let numActive = 0
    for (const [id, vec] of embMap) {
      embeddings.set(vec, id * 256)
      isActive[id] = 1
      numActive++
    }
    // 4. Clustering
    onProgress?.({ step: 'clustering', current: 0, total: 1, fraction: 0 })
    const tClu0 = performance.now()
    const hardClusters = new Int32Array(numEmbeddings).fill(-2)
    let numAhcClusters = 0
    let numVbxClusters = 0
    if (numActive >= 2) {
      const activeEmb = mat(numActive, 256)
      const activeOrigin = new Int32Array(numActive)
      let w = 0
      for (let i = 0; i < numEmbeddings; i++) {
        if (!isActive[i]) continue
        for (let d = 0; d < 256; d++) activeEmb.data[w * 256 + d] = embeddings[i * 256 + d]
        activeOrigin[w] = i
        w++
      }
      const normed = l2NormalizeRows(activeEmb)
      const ahcLabels = centroidLinkageCluster(normed, cfg.ahcThreshold, ahc =>
        onProgress?.({
          step: 'clustering',
          current: ahc.current,
          total: ahc.total,
          // Leave the top of the clustering range for PLDA/VBx refinement.
          fraction: ahc.fraction * 0.8,
        }),
      )
      let maxAhc = 0
      for (let i = 0; i < ahcLabels.length; i++) if (ahcLabels[i] > maxAhc) maxAhc = ahcLabels[i]
      numAhcClusters = maxAhc + 1
      const fea = pldaApply(activeEmb, this.plda)
      const phi = this.plda.plda.psi.slice(0, this.plda.ldaDim)
      const vbxResult = clusterVbx(fea, phi, ahcLabels, {
        Fa: cfg.vbxFa,
        Fb: cfg.vbxFb,
        maxIters: cfg.vbxMaxIters,
      })
      const surviving = []
      for (let s = 0; s < vbxResult.pi.length; s++) {
        if (vbxResult.pi[s] > 1e-7) surviving.push(s)
      }
      numVbxClusters = surviving.length
      const remap = new Map()
      surviving.forEach((s, i) => remap.set(s, i))
      for (let i = 0; i < numActive; i++) {
        let bestS = -1
        let bestG = -Infinity
        for (const s of surviving) {
          const g = vbxResult.gamma.data[i * vbxResult.gamma.cols + s]
          if (g > bestG) {
            bestG = g
            bestS = s
          }
        }
        hardClusters[activeOrigin[i]] = bestS >= 0 ? remap.get(bestS) : -2
      }
    } else if (numActive === 1) {
      numAhcClusters = 1
      numVbxClusters = 1
      for (let i = 0; i < numEmbeddings; i++) if (isActive[i]) hardClusters[i] = 0
    }
    const tClu1 = performance.now()
    onProgress?.({ step: 'clustering', current: 1, total: 1, fraction: 1 })
    // 5. Reconstruction
    onProgress?.({ step: 'reconstruction', current: 0, total: 1, fraction: 0 })
    const tRec0 = performance.now()
    const numClusters = Math.max(0, ...Array.from(hardClusters).filter(v => v >= 0)) + 1
    let segments = []
    if (numClusters > 0) {
      const sc = speakerCount(
        seg.data,
        seg.numChunks,
        seg.numFrames,
        seg.numLocalSpeakers,
        seg.chunkStarts,
        cfg.windowSec,
      )
      const clustered = applyClustering(
        seg.data,
        seg.numChunks,
        seg.numFrames,
        seg.numLocalSpeakers,
        hardClusters,
        numClusters,
      )
      const dia = toDiarization(
        clustered,
        seg.numChunks,
        seg.numFrames,
        numClusters,
        seg.chunkStarts,
        cfg.windowSec,
        sc.count,
      )
      segments = binaryToSegments(dia.binary, dia.totalFrames, numClusters, dia.frameDurationSec, {
        minDurationOff: cfg.minDurationOff,
        minDurationOn: cfg.minDurationOn,
      })
    }
    const tRec1 = performance.now()
    onProgress?.({ step: 'reconstruction', current: 1, total: 1, fraction: 1 })
    const t1 = performance.now()
    const audioDurationSec = audio.length / cfg.sampleRate
    return {
      result: { segments, numSpeakers: numClusters },
      metrics: {
        audioDurationSec,
        totalProcessingMs: t1 - t0,
        segmentationMs: tSeg1 - tSeg0,
        fbankMs: tFbk1 - tFbk0,
        embeddingMs: tEmb1 - tEmb0,
        clusteringMs: tClu1 - tClu0,
        reconstructionMs: tRec1 - tRec0,
        numChunks: seg.numChunks,
        numEmbeddings,
        numActiveEmbeddings: numActive,
        numAhcClusters,
        numVbxClusters,
        rtf: (t1 - t0) / 1000 / audioDurationSec,
      },
    }
  }
  /**
   * Streaming variant: same final result as run(), but emits partial
   * diarizations after each chunk (or group of chunks) is processed. UI can
   * paint segments progressively to give a "live" feel. Total wall time is
   * comparable to (or slightly slower than) batch — the win is in
   * time-to-first-segment, not throughput.
   *
   * Internally:
   *  1. Run full segmentation upfront (it's only ~10% of total time).
   *  2. Group the per-(chunk, local-speaker) embedding requests by chunk.
   *  3. For each group of `emitEveryNChunks` chunks: extract embeddings for
   *     those chunks, accumulate into the running set, re-cluster everything
   *     so far, reconstruct, emit a partial.
   *
   * Re-clustering on every emit gives stable globally-consistent labels (at
   * the cost of redoing work). For typical playground material (< 50 active
   * embeddings) AHC + VBx are sub-100 ms so the overhead is negligible.
   */
  async runStream(waveform, sourceSampleRate, options = {}) {
    const t0 = performance.now()
    const cfg = this.cfg
    const onProgress = options.onProgress
    const onPartial = options.onPartial
    const emitEvery = options.emitEveryNChunks ?? 4
    const audio =
      sourceSampleRate === cfg.sampleRate ? waveform : resampleLinear(waveform, sourceSampleRate, cfg.sampleRate)
    const audioDurationSec = audio.length / cfg.sampleRate
    onProgress?.({ step: 'segmentation', current: 0, total: 0, fraction: 0 })
    const tSeg0 = performance.now()
    const seg = await this.segmentation.run(audio, {
      windowSec: cfg.windowSec,
      stepRatio: cfg.segmentationStep,
      sampleRate: cfg.sampleRate,
      batchSize: cfg.segmentationBatchSize,
      batchYieldMs: cfg.batchYieldMs,
      onProgress: (current, total) =>
        onProgress?.({
          step: 'segmentation',
          current,
          total,
          fraction: total > 0 ? current / total : 0,
        }),
    })
    const tSeg1 = performance.now()
    // Build the same fbank crops as run(), but keyed by chunk so we can
    // emit one chunk-worth of embeddings at a time.
    const tFbk0 = performance.now()
    const numEmbeddings = seg.numChunks * seg.numLocalSpeakers
    const requestsByChunk = Array.from({ length: seg.numChunks }, () => [])
    const segFrameDur = cfg.windowSec / seg.numFrames
    const fbankFrameDur = 0.01
    const fbankPerSegFrame = segFrameDur / fbankFrameDur
    for (let c = 0; c < seg.numChunks; c++) {
      const audioStart = Math.round(seg.chunkStarts[c] * cfg.sampleRate)
      const audioEnd = Math.min(audioStart + seg.windowSamples, audio.length)
      const chunkAudio = audio.subarray(audioStart, audioEnd)
      let chunkBuf = chunkAudio
      if (chunkAudio.length < seg.windowSamples) {
        chunkBuf = new Float32Array(seg.windowSamples)
        chunkBuf.set(chunkAudio)
      }
      const fbank = pyannoteFbank(chunkBuf)
      const fbankFrames = fbank.numFrames
      for (let lk = 0; lk < seg.numLocalSpeakers; lk++) {
        const mask = new Uint8Array(fbankFrames)
        let nActive = 0
        for (let ff = 0; ff < fbankFrames; ff++) {
          const segF = Math.min(seg.numFrames - 1, Math.floor(ff / fbankPerSegFrame))
          const ownActive = seg.data[(c * seg.numFrames + segF) * seg.numLocalSpeakers + lk]
          if (!ownActive) continue
          if (cfg.embeddingExcludeOverlap) {
            let overlap = false
            for (let other = 0; other < seg.numLocalSpeakers; other++) {
              if (other === lk) continue
              if (seg.data[(c * seg.numFrames + segF) * seg.numLocalSpeakers + other]) {
                overlap = true
                break
              }
            }
            if (overlap) continue
          }
          mask[ff] = 1
          nActive++
        }
        if (nActive < cfg.minFbankFrames && cfg.embeddingExcludeOverlap) {
          mask.fill(0)
          nActive = 0
          for (let ff = 0; ff < fbankFrames; ff++) {
            const segF = Math.min(seg.numFrames - 1, Math.floor(ff / fbankPerSegFrame))
            if (seg.data[(c * seg.numFrames + segF) * seg.numLocalSpeakers + lk]) {
              mask[ff] = 1
              nActive++
            }
          }
        }
        if (nActive < cfg.minFbankFrames) continue
        const filtered = new Float64Array(nActive * 80)
        let writeIdx = 0
        for (let ff = 0; ff < fbankFrames; ff++) {
          if (!mask[ff]) continue
          for (let bin = 0; bin < 80; bin++) {
            filtered[writeIdx * 80 + bin] = fbank.data[ff * 80 + bin]
          }
          writeIdx++
        }
        requestsByChunk[c].push({ id: c * seg.numLocalSpeakers + lk, fbank: filtered, numFrames: nActive })
      }
    }
    const tFbk1 = performance.now()
    // Stream by chunk groups
    const embeddings = new Float32Array(numEmbeddings * 256)
    const isActive = new Uint8Array(numEmbeddings)
    const totalRequests = requestsByChunk.reduce((s, r) => s + r.length, 0)
    let processedRequests = 0
    onProgress?.({ step: 'embedding', current: 0, total: totalRequests, fraction: 0 })
    const tEmb0 = performance.now()
    let lastResult = null
    for (let groupStart = 0; groupStart < seg.numChunks; groupStart += emitEvery) {
      const groupEnd = Math.min(seg.numChunks, groupStart + emitEvery)
      const groupRequests = []
      for (let c = groupStart; c < groupEnd; c++) {
        groupRequests.push(...requestsByChunk[c])
      }
      if (groupRequests.length > 0) {
        const groupMap = await this.embedding.embedBatch(groupRequests, {
          batchSize: cfg.embeddingBatchSize,
          batchYieldMs: cfg.batchYieldMs,
        })
        for (const [id, vec] of groupMap) {
          embeddings.set(vec, id * 256)
          isActive[id] = 1
        }
        processedRequests += groupRequests.length
        onProgress?.({
          step: 'embedding',
          current: processedRequests,
          total: totalRequests,
          fraction: totalRequests > 0 ? processedRequests / totalRequests : 1,
        })
      }
      // Re-cluster + reconstruct using everything-so-far. Audio after this
      // chunk hasn't been processed yet, so we crop the diarization to the
      // chunk's end time so the timeline doesn't show empty space as
      // "no speaker".
      const lastChunkEndSec = seg.chunkStarts[groupEnd - 1] + cfg.windowSec
      lastResult = this.clusterAndReconstruct(
        embeddings,
        isActive,
        numEmbeddings,
        seg,
        cfg,
        audioDurationSec,
        t0,
        tSeg1 - tSeg0,
        tFbk1 - tFbk0,
        performance.now() - tEmb0,
        Math.min(lastChunkEndSec, audioDurationSec),
      )
      onPartial?.({ result: lastResult.result, metrics: lastResult.metrics, isFinal: groupEnd >= seg.numChunks })
    }
    if (!lastResult) {
      // No active embeddings at all — emit empty.
      lastResult = this.clusterAndReconstruct(
        embeddings,
        isActive,
        numEmbeddings,
        seg,
        cfg,
        audioDurationSec,
        t0,
        tSeg1 - tSeg0,
        tFbk1 - tFbk0,
        0,
        audioDurationSec,
      )
      onPartial?.({ result: lastResult.result, metrics: lastResult.metrics, isFinal: true })
    }
    return lastResult
  }
  /**
   * Shared cluster + reconstruct path for the streaming pipeline. Mirrors
   * the tail of run() but accepts pre-computed timing slabs and an optional
   * crop horizon (so streaming partials don't claim "no speaker" on audio
   * that simply hasn't been processed yet).
   */
  clusterAndReconstruct(
    embeddings,
    isActive,
    numEmbeddings,
    seg,
    cfg,
    audioDurationSec,
    t0,
    segmentationMs,
    fbankMs,
    embeddingMsSoFar,
    cropHorizonSec,
  ) {
    let numActive = 0
    for (let i = 0; i < numEmbeddings; i++) if (isActive[i]) numActive++
    const tClu0 = performance.now()
    const hardClusters = new Int32Array(numEmbeddings).fill(-2)
    let numAhcClusters = 0
    let numVbxClusters = 0
    if (numActive >= 2) {
      const activeEmb = mat(numActive, 256)
      const activeOrigin = new Int32Array(numActive)
      let w = 0
      for (let i = 0; i < numEmbeddings; i++) {
        if (!isActive[i]) continue
        for (let d = 0; d < 256; d++) activeEmb.data[w * 256 + d] = embeddings[i * 256 + d]
        activeOrigin[w] = i
        w++
      }
      const normed = l2NormalizeRows(activeEmb)
      const ahcLabels = centroidLinkageCluster(normed, cfg.ahcThreshold)
      let maxAhc = 0
      for (let i = 0; i < ahcLabels.length; i++) if (ahcLabels[i] > maxAhc) maxAhc = ahcLabels[i]
      numAhcClusters = maxAhc + 1
      const fea = pldaApply(activeEmb, this.plda)
      const phi = this.plda.plda.psi.slice(0, this.plda.ldaDim)
      const vbxResult = clusterVbx(fea, phi, ahcLabels, {
        Fa: cfg.vbxFa,
        Fb: cfg.vbxFb,
        maxIters: cfg.vbxMaxIters,
      })
      const surviving = []
      for (let s = 0; s < vbxResult.pi.length; s++) if (vbxResult.pi[s] > 1e-7) surviving.push(s)
      numVbxClusters = surviving.length
      const remap = new Map()
      surviving.forEach((s, i) => remap.set(s, i))
      for (let i = 0; i < numActive; i++) {
        let bestS = -1
        let bestG = -Infinity
        for (const s of surviving) {
          const g = vbxResult.gamma.data[i * vbxResult.gamma.cols + s]
          if (g > bestG) {
            bestG = g
            bestS = s
          }
        }
        hardClusters[activeOrigin[i]] = bestS >= 0 ? remap.get(bestS) : -2
      }
    } else if (numActive === 1) {
      numAhcClusters = numVbxClusters = 1
      for (let i = 0; i < numEmbeddings; i++) if (isActive[i]) hardClusters[i] = 0
    }
    const tClu1 = performance.now()
    const tRec0 = performance.now()
    const numClusters = Math.max(0, ...Array.from(hardClusters).filter(v => v >= 0)) + 1
    let segments = []
    if (numClusters > 0) {
      const sc = speakerCount(
        seg.data,
        seg.numChunks,
        seg.numFrames,
        seg.numLocalSpeakers,
        seg.chunkStarts,
        cfg.windowSec,
      )
      const clustered = applyClustering(
        seg.data,
        seg.numChunks,
        seg.numFrames,
        seg.numLocalSpeakers,
        hardClusters,
        numClusters,
      )
      const dia = toDiarization(
        clustered,
        seg.numChunks,
        seg.numFrames,
        numClusters,
        seg.chunkStarts,
        cfg.windowSec,
        sc.count,
      )
      segments = binaryToSegments(dia.binary, dia.totalFrames, numClusters, dia.frameDurationSec, {
        minDurationOff: cfg.minDurationOff,
        minDurationOn: cfg.minDurationOn,
      })
      // Crop to what we've actually processed so far (streaming).
      if (cropHorizonSec < audioDurationSec) {
        segments = segments
          .filter(s => s.start < cropHorizonSec)
          .map(s => (s.end > cropHorizonSec ? { ...s, end: cropHorizonSec } : s))
      }
    }
    const tRec1 = performance.now()
    const t1 = performance.now()
    return {
      result: { segments, numSpeakers: numClusters },
      metrics: {
        audioDurationSec,
        totalProcessingMs: t1 - t0,
        segmentationMs,
        fbankMs,
        embeddingMs: embeddingMsSoFar,
        clusteringMs: tClu1 - tClu0,
        reconstructionMs: tRec1 - tRec0,
        numChunks: seg.numChunks,
        numEmbeddings,
        numActiveEmbeddings: numActive,
        numAhcClusters,
        numVbxClusters,
        rtf: (t1 - t0) / 1000 / audioDurationSec,
      },
    }
  }
}
//# sourceMappingURL=pipeline.js.map
