import type { ProjectActivity } from '@/api/repositoryProjects'

export const workspaceTabs = {
  ask: '提问', upgrade: '升级评估', trial: 'Agent 试改', reports: '项目报告', history: '运行历史',
} as const
export type WorkspaceTab = keyof typeof workspaceTabs

export function projectLocation(id: string, tab: WorkspaceTab, entry?: string) {
  return { name: 'source-project', params: { id }, query: { tab, ...(entry ? { entry } : {}) } }
}

export const activityKinds = {
  QUESTION: '项目问答', UPGRADE: '升级评估', DECISION: '系统决策', TRIAL: 'Agent 试改',
} as const

export function activityTab(entry: ProjectActivity): WorkspaceTab {
  if (entry.kind === 'TRIAL') return 'trial'
  if (entry.kind === 'UPGRADE') return 'upgrade'
  return entry.kind === 'QUESTION' ? 'ask' : 'history'
}

const statuses: Record<string, string> = {
  CREATED: '排队中', QUEUED: '排队中', RUNNING: '执行中', SUCCEEDED: '已完成', FAILED: '失败',
  PAUSED: '已暂停', CANCELLED: '已取消', INTERRUPTED: '已中断', TIMED_OUT: '超时', BLOCKED: '受阻',
  BASELINE: '构建基线', ANALYZING: '分析源码', EDITING: '修改独立副本', TESTING: '运行回归',
}
export const activityStatus = (status: string) => statuses[status] ?? status

export function activityTitle(entry: ProjectActivity) {
  if (entry.kind === 'QUESTION' && entry.title.startsWith('整仓分析 · ') && entry.title.includes('\n')) {
    return entry.title.slice(entry.title.indexOf('\n') + 1)
  }
  return entry.currentVersion && entry.targetVersion && entry.kind === 'UPGRADE'
    ? `${entry.title} ${entry.currentVersion} → ${entry.targetVersion}` : entry.title
}
