/**
 * Centroid-linkage AHC for speaker embeddings.
 *
 * The upstream diarization-js 0.1.0 implementation rescans every alive pair
 * after every merge, which is cubic in the number of embeddings. This version
 * keeps the same linkage, threshold and merge choice, stores pair distances
 * once, and maintains a small witness set per row so the next global pair can
 * be found without rescanning all pairs.
 */
export function centroidLinkageCluster(data, threshold, onProgress) {
  const n = data.rows
  const d = data.cols
  const labels = new Int32Array(n)
  if (n === 0) return labels
  if (n === 1) {
    labels[0] = 0
    return labels
  }

  const K = Math.min(8, n - 1)
  const dist = new Float32Array((n * (n - 1)) / 2)
  const rowStart = new Float64Array(n)
  for (let i = 0; i < n; i++) rowStart[i] = i * n - (i * (i + 1)) / 2
  const pidx = (i, j) => rowStart[i] + (j - i - 1)
  const distance = (i, j) => dist[i < j ? pidx(i, j) : pidx(j, i)]

  const centroids = new Float64Array(data.data)
  const counts = new Int32Array(n)
  const alive = new Uint8Array(n)
  const witness = new Int32Array(n * K).fill(-1)
  const nearest = new Int32Array(n)
  const nearestDist = new Float64Array(n)
  const versions = new Uint32Array(n)
  const next = new Int32Array(n)
  const head = new Int32Array(n)
  const tail = new Int32Array(n)
  for (let i = 0; i < n; i++) {
    counts[i] = 1
    alive[i] = 1
    nearest[i] = -1
    nearestDist[i] = Infinity
    head[i] = i
    tail[i] = i
    next[i] = -1
  }

  const initProgressEvery = Math.max(1, Math.floor(n / 32))
  const reportInit = () => onProgress?.({ current: 0, total: n - 1, fraction: 0 })
  reportInit()
  for (let i = 0; i < n; i++) {
    const ai = i * d
    for (let j = i + 1; j < n; j++) {
      const bj = j * d
      let s = 0
      for (let k = 0; k < d; k++) {
        const delta = centroids[ai + k] - centroids[bj + k]
        s += delta * delta
      }
      dist[pidx(i, j)] = s
    }
    if ((i + 1) % initProgressEvery === 0) reportInit()
  }

  const heapD = []
  const heapI = []
  const heapJ = []
  const heapV = []
  const less = (di, ii, ji, dj, ij, jj) => {
    if (di !== dj) return di < dj
    const ai = ii < ji ? ii : ji
    const bi = ii < ji ? ji : ii
    const aj = ij < jj ? ij : jj
    const bj = ij < jj ? jj : ij
    return ai !== aj ? ai < aj : bi < bj
  }
  const push = (di, i, j, v) => {
    let k = heapD.length
    heapD.push(di)
    heapI.push(i)
    heapJ.push(j)
    heapV.push(v)
    while (k > 0) {
      const p = (k - 1) >> 1
      if (!less(heapD[k], heapI[k], heapJ[k], heapD[p], heapI[p], heapJ[p])) break
      ;[heapD[k], heapD[p]] = [heapD[p], heapD[k]]
      ;[heapI[k], heapI[p]] = [heapI[p], heapI[k]]
      ;[heapJ[k], heapJ[p]] = [heapJ[p], heapJ[k]]
      ;[heapV[k], heapV[p]] = [heapV[p], heapV[k]]
      k = p
    }
  }
  const pop = () => {
    const out = [heapD[0], heapI[0], heapJ[0], heapV[0]]
    const last = heapD.length - 1
    if (last > 0) {
      heapD[0] = heapD[last]
      heapI[0] = heapI[last]
      heapJ[0] = heapJ[last]
      heapV[0] = heapV[last]
    }
    heapD.pop()
    heapI.pop()
    heapJ.pop()
    heapV.pop()
    let k = 0
    while (true) {
      const l = k * 2 + 1
      if (l >= heapD.length) break
      const r = l + 1
      let child = l
      if (r < heapD.length && less(heapD[r], heapI[r], heapJ[r], heapD[l], heapI[l], heapJ[l])) child = r
      if (!less(heapD[child], heapI[child], heapJ[child], heapD[k], heapI[k], heapJ[k])) break
      ;[heapD[k], heapD[child]] = [heapD[child], heapD[k]]
      ;[heapI[k], heapI[child]] = [heapI[child], heapI[k]]
      ;[heapJ[k], heapJ[child]] = [heapJ[child], heapJ[k]]
      ;[heapV[k], heapV[child]] = [heapV[child], heapV[k]]
      k = child
    }
    return out
  }

  const updateNearest = (i, j, value) => {
    if (nearest[i] === j && nearestDist[i] === value) return
    nearest[i] = j
    nearestDist[i] = value
    versions[i] = (versions[i] + 1) >>> 0
    push(value, i, j, versions[i])
  }

  /**
   * Rebuild the top-K witness set of one row and return its nearest member.
   * A witness set is valid when every cluster outside it is at least as far as
   * its farthest member; the nearest cluster is then always among witnesses.
   */
  const rebuildWitness = i => {
    const base = i * K
    witness.fill(-1, base, base + K)
    let count = 0
    let worstAt = -1
    let worstDist = -1
    let worstId = -1
    for (let j = 0; j < n; j++) {
      if (j === i || !alive[j]) continue
      const dd = distance(i, j)
      if (count < K) {
        witness[base + count] = j
        count++
        if (dd > worstDist || (dd === worstDist && j > worstId)) {
          worstDist = dd
          worstId = j
          worstAt = count - 1
        }
        if (count === K) {
          worstAt = 0
          worstDist = distance(i, witness[base])
          worstId = witness[base]
          for (let m = 1; m < K; m++) {
            const id = witness[base + m]
            const md = distance(i, id)
            if (md > worstDist || (md === worstDist && id > worstId)) {
              worstDist = md
              worstId = id
              worstAt = m
            }
          }
        }
        continue
      }
      if (dd > worstDist || (dd === worstDist && j > worstId)) continue
      witness[base + worstAt] = j
      worstAt = 0
      worstDist = distance(i, witness[base])
      worstId = witness[base]
      for (let m = 1; m < K; m++) {
        const id = witness[base + m]
        const md = distance(i, id)
        if (md > worstDist || (md === worstDist && id > worstId)) {
          worstDist = md
          worstId = id
          worstAt = m
        }
      }
    }
    let bestJ = -1
    let bestD = Infinity
    for (let m = 0; m < count; m++) {
      const j = witness[base + m]
      const dd = distance(i, j)
      if (dd < bestD || (dd === bestD && j < bestJ)) {
        bestD = dd
        bestJ = j
      }
    }
    updateNearest(i, bestJ, bestD)
    return { bestJ, bestD, count }
  }

  for (let i = 0; i < n; i++) {
    rebuildWitness(i)
    if ((i + 1) % initProgressEvery === 0) reportInit()
  }
  for (let i = 0; i < n; i++) push(nearestDist[i], i, nearest[i], versions[i])

  const threshold2 = threshold * threshold
  let merged = 0
  const progressEvery = Math.max(1, Math.floor((n - 1) / 200))
  while (heapD.length > 0) {
    let d0, i, j, v
    let valid = false
    while (heapD.length > 0) {
      ;[d0, i, j, v] = pop()
      if (alive[i] && alive[j] && nearest[i] === j && versions[i] === v && nearestDist[i] === d0) {
        valid = true
        break
      }
    }
    if (!valid) break
    if (d0 >= threshold2) break
    const a = i < j ? i : j
    const b = i < j ? j : i
    merged++
    if (onProgress && (merged === 1 || merged % progressEvery === 0)) {
      onProgress({ current: merged, total: n - 1, fraction: merged / (n - 1) })
    }

    const ac = a * d
    const bc = b * d
    const newCount = counts[a] + counts[b]
    for (let k = 0; k < d; k++) {
      centroids[ac + k] = (centroids[ac + k] * counts[a] + centroids[bc + k] * counts[b]) / newCount
    }
    counts[a] = newCount
    alive[b] = 0
    next[tail[a]] = head[b]
    tail[a] = tail[b]

    for (let c = 0; c < n; c++) {
      if (c === a || !alive[c]) continue
      const base = c * K
      let oldMax = -1
      let hasA = false
      for (let m = 0; m < K; m++) {
        const id = witness[base + m]
        if (id < 0) continue
        if (id === a) hasA = true
        const dd = distance(c, id)
        if (dd > oldMax) oldMax = dd
      }
      const cc = c * d
      let s = 0
      for (let k = 0; k < d; k++) {
        const delta = centroids[ac + k] - centroids[cc + k]
        s += delta * delta
      }
      dist[pidx(a < c ? a : c, a < c ? c : a)] = s

      // B is gone. A's distance changed; keep A in the witness set only while
      // it is still no farther than the old witness bound.
      let count = 0
      for (let m = 0; m < K; m++) {
        const id = witness[base + m]
        if (id < 0 || id === b || (id === a && s > oldMax)) continue
        witness[base + count++] = id
      }
      for (let m = count; m < K; m++) witness[base + m] = -1
      if (count === 0) {
        rebuildWitness(c)
        continue
      }
      let currentMax = -1
      for (let m = 0; m < count; m++) {
        const dd = distance(c, witness[base + m])
        if (dd > currentMax) currentMax = dd
      }
      if (!(hasA && s <= oldMax) && s < currentMax) {
        if (count < K) {
          witness[base + count++] = a
        } else {
          let worstAt = 0
          let worstDist = distance(c, witness[base])
          for (let m = 1; m < count; m++) {
            const md = distance(c, witness[base + m])
            if (md > worstDist) {
              worstDist = md
              worstAt = m
            }
          }
          witness[base + worstAt] = a
        }
      }

      let bestJ = -1
      let bestD = Infinity
      for (let m = 0; m < count; m++) {
        const id = witness[base + m]
        const dd = distance(c, id)
        if (dd < bestD || (dd === bestD && id < bestJ)) {
          bestD = dd
          bestJ = id
        }
      }
      updateNearest(c, bestJ, bestD)
    }
    rebuildWitness(a)

    if (heapD.length > 8 * n) {
      heapD.length = 0
      heapI.length = 0
      heapJ.length = 0
      heapV.length = 0
      for (let c = 0; c < n; c++) {
        if (alive[c] && nearest[c] >= 0) push(nearestDist[c], c, nearest[c], versions[c])
      }
    }
  }
  if (onProgress && merged > 0 && merged % progressEvery !== 0) {
    onProgress({ current: merged, total: n - 1, fraction: merged / (n - 1) })
  }

  let nextLabel = 0
  for (let a = 0; a < n; a++) {
    if (!alive[a]) continue
    for (let m = head[a]; m !== -1; m = next[m]) labels[m] = nextLabel
    nextLabel++
  }
  return labels
}
