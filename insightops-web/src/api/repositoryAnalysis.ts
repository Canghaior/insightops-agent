import { apiClient } from './client'

export async function launchRepositoryAnalysis(input: {
  requestId: string
  rootName: string
  source: Blob
  focus: string
  modelChoice: string
}): Promise<{ runId: string; duplicate: boolean }> {
  const form = new FormData()
  form.append('requestId', input.requestId)
  form.append('rootName', input.rootName)
  form.append('source', input.source, 'repository-files.json.gz')
  if (input.focus) form.append('focus', input.focus)
  if (input.modelChoice) form.append('modelChoice', input.modelChoice)
  const response = await apiClient.post<{ data: { runId: string; duplicate: boolean } }>(
    '/repository-analyses', form, { timeout: 60_000 },
  )
  return response.data.data
}
