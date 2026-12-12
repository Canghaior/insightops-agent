import { isAxiosError } from 'axios'
import { apiClient } from './client'

export type LocalRunStatus = 'QUEUED' | 'ANALYZING' | 'BASELINE' | 'EDITING' | 'TESTING' |
  'SUCCEEDED' | 'FAILED' | 'BLOCKED' | 'CANCELLED' | 'INTERRUPTED'

export type LocalToolchain = 'MAVEN' | 'PYTEST' | 'CMAKE'

export interface LocalExecutionInput {
  requestId: string
  workspace: string
  sourceRevision: string
  modelChoice: string
  instruction: string
  writeScopes: string[]
  buildPlan?: { mode: 'ALL_TESTS' | 'SELECTED_CLASSES'; testClasses: string[]; toolchain?: LocalToolchain }
}

export interface LocalRun {
  id: string
  taskVersionId: string
  baselineVersion: number | null
  toolchainSnapshot?: { manifestPath: string; manifestSha256: string; imageId: string }
  input: LocalExecutionInput & { continuation?: { runId: string; patchSha256: string; round: number } }
  status: LocalRunStatus
  createdAt: string
  finishedAt: string | null
  cancelRequested: boolean
  note: string
  verificationId: string | null
  patchSha256: string | null
  canContinue: boolean
}

export interface LocalRunEvent {
  sequence: number
  type: string
  message: string
  createdAt: string
  details: Record<string, unknown>
}

export interface LocalOverview {
  enabled: boolean
  taskReady: boolean
  workspaces: { id: string; revision: string; toolchains?: LocalToolchain[] }[]
  models: { id: string; label: string; provider: string }[]
  runs: LocalRun[]
}

export type VerificationState = 'NOT_RUN' | 'BLOCKED' | 'FAILED' | 'PASSED'
export interface LocalVerification {
  required: 'STARTUP' | 'HTTP' | 'BUSINESS'
  status: VerificationState
  reason: string
  evidenceSha256: string
  rows: Array<Record<'compile' | 'tests' | 'startup' | 'http' | 'business' | 'status', VerificationState> & {
    reason: string
    observation: {
      label: string
      sampleId: string
      candidate: boolean
      sourceRevision: string
      runtime?: {
        httpCode: number | null
        measurements?: Record<string, string>
        checks?: Record<string, boolean>
      } | null
    }
  }>
}

export interface LocalExecutionDetail { run: LocalRun; events: LocalRunEvent[]; verification?: LocalVerification | null }

export interface GitBranch { name: string; revision: string; checkedOut: boolean }
export interface GitSelection { repository: string; branch: string; rollbackOf?: string | null }
export interface GitPlan extends GitSelection { revision: string; resultTree: string; patchSha256: string }
export interface GitPreview { plan: GitPlan; testedTree: boolean; paths: string[]; diff: string }
export interface GitChange {
  id: string
  plan: GitPlan
  commit: string
  state: 'PENDING' | 'COMMITTED' | 'REJECTED'
  message: string
  recordedAt: string
}

export interface WorktreeReceipt {
  previewId: string
  directory: string
  changedPaths: string[]
  recordedAt: string
}

export interface WorktreeSettings {
  target: { id: string; directory: string } | null
  canSetTarget: boolean
  lastApplication: WorktreeReceipt | null
}

export interface WorktreePreview {
  previewId: string
  directory: string
  files: { path: string; added: boolean; pending: boolean }[]
  diff: string
}

export interface RegressionComparison {
  baselineExecuted: number
  baselinePassingOnCandidate: number
  failedThenPassed: number
  undistinguished: number
  cases: { suite: string; className: string; name: string; outcome: 'FAILURE_TO_PASS' | 'UNCONFIRMED'; reason: string }[]
  testFiles: string[]
  unobservedTestSources?: string[]
  limitation: string
}

const path = (report: string, task: string) =>
  `/reports/${encodeURIComponent(report)}/tasks/versions/${encodeURIComponent(task)}/local-execution`
const runPath = (report: string, task: string, id: string) => `${path(report, task)}/runs/${encodeURIComponent(id)}`

export async function localExecutionOverview(report: string, task: string) {
  return (await apiClient.get<{ data: LocalOverview }>(path(report, task))).data.data
}

export async function startLocalExecution(report: string, task: string, input: LocalExecutionInput) {
  return (await apiClient.post<{ data: LocalRun }>(`${path(report, task)}/runs`, input, { timeout: 35_000 })).data.data
}

export async function continueLocalExecution(report: string, task: string, id: string, requestId: string, instruction: string, modelChoice?: string) {
  return (await apiClient.post<{ data: LocalRun }>(`${runPath(report, task, id)}/continue`, { requestId, instruction, modelChoice },
    { timeout: 35_000 })).data.data
}

export async function fetchLocalExecution(report: string, task: string, id: string) {
  return (await apiClient.get<{ data: LocalExecutionDetail }>(runPath(report, task, id))).data.data
}

export async function cancelLocalExecution(report: string, task: string, id: string) {
  return (await apiClient.post<{ data: LocalRun }>(`${runPath(report, task, id)}/cancel`)).data.data
}

export async function fetchLocalPatch(report: string, task: string, id: string, round = false) {
  return (await apiClient.get<string>(`${runPath(report, task, id)}/${round ? 'round-patch' : 'patch'}`, { responseType: 'text' })).data
}

export async function fetchLocalEvidence(report: string, task: string, id: string) {
  try {
    return (await apiClient.get<Blob>(`${runPath(report, task, id)}/evidence.zip`,
      { responseType: 'blob', timeout: 90_000 })).data
  } catch (cause) {
    // Axios also delivers the server's problem details as a Blob on download failures.
    if (isAxiosError(cause) && cause.response?.status === 409) {
      const body = cause.response.data
      if (body instanceof Blob && body.type.includes('json')) {
        const problem = await body.text().then(text => JSON.parse(text)).catch(() => null)
        if (typeof problem?.detail === 'string') cause.response.data = { detail: problem.detail }
      }
    }
    throw cause
  }
}

export async function listGitBranches(report: string, task: string, id: string, repository: string) {
  return (await apiClient.get<{ data: GitBranch[] }>(`${runPath(report, task, id)}/branches`, { params: { repository } })).data.data
}

export async function listGitChanges(report: string, task: string, id: string) {
  return (await apiClient.get<{ data: GitChange[] }>(`${runPath(report, task, id)}/applications`)).data.data
}

export async function previewGitChange(report: string, task: string, id: string, selection: GitSelection) {
  return (await apiClient.post<{ data: GitPreview }>(`${runPath(report, task, id)}/applications/preview`,
    selection, { timeout: 90_000 })).data.data
}

export async function confirmGitChange(report: string, task: string, id: string, requestId: string, plan: GitPlan) {
  return (await apiClient.post<{ data: GitChange }>(`${runPath(report, task, id)}/applications`,
    { requestId, plan }, { timeout: 120_000 })).data.data
}

export async function fetchWorktreeSettings(report: string, task: string, id: string) {
  return (await apiClient.get<{ data: WorktreeSettings }>(runPath(report, task, id) + '/worktree-target')).data.data
}

export async function setWorktreeTarget(report: string, task: string, id: string, directory: string | null) {
  return (await apiClient.put<{ data: WorktreeSettings }>(runPath(report, task, id) + '/worktree-target', { directory })).data.data
}

export async function previewWorktreeChange(report: string, task: string, id: string) {
  return (await apiClient.post<{ data: WorktreePreview }>(runPath(report, task, id) + '/worktree-applications/preview',
    undefined, { timeout: 90_000 })).data.data
}

export async function confirmWorktreeChange(report: string, task: string, id: string, previewId: string) {
  return (await apiClient.post<{ data: WorktreeReceipt }>(runPath(report, task, id) + '/worktree-applications',
    { previewId }, { timeout: 120_000 })).data.data
}
