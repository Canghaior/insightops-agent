import { isAxiosError } from 'axios'

import { apiClient } from './client'
import type { ImportStatus } from './repositoryAnalysis'

export interface SourceProject {
  id: string
  name: string
  rootName: string
  version: number
  fileCount: number
  importedAt: string
}

export interface SavedRepositoryImport {
  id: string
  runId: string
  rootName: string
  fileCount: number
  importedAt: string
}

export interface SourceProjectTask {
  runId: string
  question: string
  status: string
  version: number
  createdAt: string
}

export type ProjectActivityView = 'HISTORY' | 'REPORTS' | 'TRIAL_REPORTS'
export type ProjectActivityKind = 'QUESTION' | 'UPGRADE' | 'DECISION' | 'TRIAL'
export interface ProjectActivity {
  id: string
  runId: string
  kind: ProjectActivityKind
  title: string
  status: string
  sourceVersion: number | null
  currentVersion: string | null
  targetVersion: string | null
  createdAt: string
  reportId: string | null
  reportTitle: string | null
  trialReady: boolean
  taskVersionId: string | null
}
export interface ProjectActivityPage { items: ProjectActivity[]; hasMore: boolean }

export interface SourceProjectBaseline {
  systemId: string
  baselineId: string
  capturedAt: string
}

export interface ProjectBaselineCapture {
  requestId: string
  sourceVersion: number
  dependencyTree: string
  mavenVersion: string
  runtimeEvidence: string
  focusDependencies?: string[]
}

export interface ProjectUpgradeValue {
  version: string
  path: string
  line: number
  evidence: string
}

export interface ProjectUpgradeProfile {
  name: string
  sourceVersion: number
  systemId: string
  baselineId: string
  systemRevision: number
  java: ProjectUpgradeValue | null
  components: { id: string; label: string; current: ProjectUpgradeValue; targets: string[] }[]
}

export interface SourceProjectDetail {
  project: SourceProject
  baseline?: SourceProjectBaseline | null
  tasks: SourceProjectTask[]
  hasMore: boolean
}

export interface ProjectTaskRequest {
  requestId: string
  version: number
  focus: string
  modelChoice: string
}

const base = '/repository-projects'

export async function listSourceProjects() {
  const response = await apiClient.get<{ data: SourceProject[] }>(base)
  return response.data.data
}

export async function listSavedRepositoryImports() {
  const response = await apiClient.get<{ data: SavedRepositoryImport[] }>(base + '/imports')
  return response.data.data
}

export async function createSourceProject(importId: string, name: string) {
  const response = await apiClient.post<{ data: SourceProject }>(base, { importId, name })
  return response.data.data
}

export async function getSourceProject(id: string, page: number) {
  const response = await apiClient.get<{ data: SourceProjectDetail }>(base + '/' + id, { params: { page } })
  return response.data.data
}

export async function getProjectActivity(id: string, view: ProjectActivityView, page: number) {
  const path = `${base}/${encodeURIComponent(id)}/activity`
  return (await apiClient.get<{ data: ProjectActivityPage }>(path, { params: { view, page } })).data.data
}

export async function getProjectActivityEntry(id: string, entry: string) {
  const path = `${base}/${encodeURIComponent(id)}/activity/${encodeURIComponent(entry)}`
  return (await apiClient.get<{ data: ProjectActivity }>(path)).data.data
}

export async function captureProjectBaseline(id: string, input: ProjectBaselineCapture) {
  const response = await apiClient.post<{ data: SourceProjectBaseline }>(base + '/' + id + '/upgrade-baseline', input)
  return response.data.data
}

export async function projectDecisionSystem(id: string) {
  return (await apiClient.post<{ data: { systemId: string } }>(base + '/' + encodeURIComponent(id) + '/decision-system')).data.data
}

export async function projectUpgradeProfile(id: string): Promise<ProjectUpgradeProfile> {
  return (await apiClient.get(base + '/' + encodeURIComponent(id) + '/upgrade-profile')).data.data
}

export async function launchProjectUpgrade(id: string, input: Pick<ProjectUpgradeProfile, 'sourceVersion' | 'baselineId' | 'systemRevision'>
  & { requestId: string; componentId: string; targetVersion: string; modelChoice?: string }): Promise<{ runId: string }> {
  return (await apiClient.post(base + '/' + encodeURIComponent(id) + '/upgrade-runs', input)).data.data
}

export async function launchSourceProjectTask(id: string, input: ProjectTaskRequest) {
  const response = await apiClient.post<{ data: { runId: string; duplicate: boolean } }>(
    base + '/' + id + '/tasks', input,
  )
  return response.data.data
}

function importPath(id: string, importId: string) {
  return base + '/' + id + '/imports/' + importId
}

export async function beginSourceProjectUpdate(id: string, importId: string, rootName: string, signal: AbortSignal) {
  const response = await apiClient.post<{ data: ImportStatus }>(importPath(id, importId), { rootName }, { signal })
  return response.data.data
}

export async function publishSourceProjectUpdate(
  id: string, importId: string, batchCount: number, baseVersion: number, signal: AbortSignal,
) {
  const response = await apiClient.post<{ data: SourceProject }>(
    importPath(id, importId) + '/publish', { batchCount, baseVersion }, { signal },
  )
  return response.data.data
}

export function sourceProjectError(reason: unknown, fallback: string) {
  if (isAxiosError(reason)) return reason.response?.data?.detail || reason.response?.data?.message || fallback
  return reason instanceof Error ? reason.message : fallback
}
