import { appendRepositoryBatch, type ImportStatus } from '@/api/repositoryAnalysis'

import { repositoryBatches, type RepositorySelection } from './repositorySource'

export interface RepositoryUpload {
  id: string
  rootName: string
  batches: ReturnType<typeof repositoryBatches>
  started: boolean
  exhausted: boolean
  readFailed: boolean
  nextBatch: number
  fileCount: number
  pending?: globalThis.Blob
}

type BeginUpload = (id: string, rootName: string, signal: AbortSignal) => Promise<ImportStatus>

export function createRepositoryUpload(selection: RepositorySelection): RepositoryUpload {
  return {
    id: globalThis.crypto.randomUUID(), rootName: selection.rootName, batches: repositoryBatches(selection),
    started: false, exhausted: false, readFailed: false, nextBatch: 0, fileCount: 0,
  }
}

export async function transferRepositoryUpload(
  upload: RepositoryUpload, begin: BeginUpload, signal: AbortSignal, onProgress: (fileCount: number) => void,
) {
  if (!upload.started) {
    await begin(upload.id, upload.rootName, signal)
    upload.started = true
  }
  while (!signal.aborted && !upload.exhausted) {
    if (!upload.pending) {
      const next = await upload.batches.next().catch(reason => {
        upload.readFailed = true
        throw reason
      })
      if (next.done) {
        upload.exhausted = true
        break
      }
      upload.pending = next.value
    }
    const status = await appendRepositoryBatch(upload.id, upload.nextBatch, upload.pending, signal)
    upload.pending = undefined
    upload.nextBatch = status.nextBatch
    upload.fileCount = status.fileCount
    onProgress(upload.fileCount)
  }
  if (!signal.aborted && !upload.fileCount) throw new Error('这些文件里没有可读取的 UTF-8 文本。')
}
