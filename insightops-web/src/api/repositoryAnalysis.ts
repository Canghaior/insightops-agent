import { apiClient } from './client'

export interface ImportStatus { nextBatch: number; fileCount: number }

function importUrl(id: string) {
  return `/repository-analyses/imports/${id}`
}

export async function beginRepositoryImport(id: string, rootName: string, signal: AbortSignal) {
  const response = await apiClient.post<{ data: ImportStatus }>(importUrl(id), { rootName }, { signal })
  return response.data.data
}

export async function appendRepositoryBatch(id: string, number: number, batch: Blob, signal: AbortSignal) {
  const form = new FormData()
  form.append('batch', batch, 'batch.json')
  const response = await apiClient.post<{ data: ImportStatus }>(
    `${importUrl(id)}/batches/${number}`, form, { timeout: 60_000, signal },
  )
  return response.data.data
}

export async function launchRepositoryAnalysis(id: string, input: {
  batchCount: number
  focus: string
  modelChoice: string
}, signal: AbortSignal): Promise<{ runId: string; duplicate: boolean }> {
  const response = await apiClient.post<{ data: { runId: string; duplicate: boolean } }>(
    `${importUrl(id)}/runs`, input, { signal },
  )
  return response.data.data
}
