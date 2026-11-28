import { apiClient } from './client'
import type { EvidenceQuality } from './runs'

export type ReportEventType = 'GITHUB_RELEASE' | 'GITHUB_ISSUE' | 'GITHUB_PULL_REQUEST' | 'GITHUB_SECURITY_ADVISORY'
export type DeliveryStatus = 'PENDING' | 'RUNNING' | 'RETRY_WAIT' | 'SUCCEEDED' | 'FAILED'

export interface ReportItem {
  analysisId: string; projectId: string; projectName: string; eventType: ReportEventType
  versionTag: string | null; eventTitle: string; sourceUrl: string; riskLevel: 'LOW' | 'MEDIUM' | 'HIGH'
  recommendation: string; evidenceStatus: string; oneLineSummary: string; majorChanges: string[]
  javaImpact: string | null; upgradeValue: string | null; risks: string[]; recommendedActions: string[]
  evidenceUrls: string[]; occurredAt: string; completedAt: string
}

export interface ResearchReport {
  id: string; title: string; reportType: string; periodStart: string; periodEnd: string
  projectIds: string[]; eventTypes: ReportEventType[]; itemCount: number; highRiskCount: number
  items: ReportItem[]; markdown: string; createdAt: string
  research?: { runId?: string; answer?: string; sources: string[]; evidenceQuality?: EvidenceQuality | null; citations?: import('./claimReviews').ClaimSource[]; evidence?: { claimReviewVersion?: number; passages?: import('./claimReviews').SourcePassage[] }[]; inputs?: { engineeringBaseline?: import('./engineeringBaselines').EngineeringBaseline; assessmentType?: string; currentVersion?: string; targetVersion?: string; archiveEndpointsOnly?: boolean; sourceEvent?: { sourceUrl?: string }; systemSnapshot?: { id?: string; revision: number } } } | null
}
export interface ReportPage { items: ResearchReport[]; page: number; size: number; total: number }
export interface CreateReportCommand {
  title: string; periodStart: string; periodEnd: string; projectIds: string[]
  eventTypes: ReportEventType[]; maxItems: number
}
export interface DeliveryChannel {
  id: string; name: string; type: 'WEBHOOK'; endpointMasked: string
  enabled: boolean; createdAt: string; updatedAt: string
}
export interface DeliveryRecord {
  id: string; reportId: string; reportTitle: string; channelId: string; channelName: string
  channelType: 'WEBHOOK'; endpointMasked: string; status: DeliveryStatus; attempts: number
  maxAttempts: number; responseCode: number | null; durationMs: number | null; lastError: string | null
  nextAttemptAt: string; sentAt: string | null; createdAt: string; updatedAt: string
}
export interface DeliveryPage { items: DeliveryRecord[]; page: number; size: number; total: number }

export function isPublicHttpsWebhookUrl(raw: string): boolean {
  try {
    const url = new URL(raw)
    const host = url.hostname.toLowerCase().replace(/^\[|\]$/g, '')
    if (url.protocol !== 'https:' || !host || url.username || url.password || url.hash) return false
    if (url.port && url.port !== '443') return false
    if (host === 'localhost' || host.endsWith('.localhost')) return false
    if (host === '::1' || host.startsWith('fc') || host.startsWith('fd') || host.startsWith('fe80:')) return false
    const octets = host.split('.').map(Number)
    if (octets.length === 4 && octets.every(value => Number.isInteger(value) && value >= 0 && value <= 255)) {
      const [first, second] = octets
      if (first === 10 || first === 127 || first === 0 || first >= 224
        || (first === 169 && second === 254) || (first === 172 && second >= 16 && second <= 31)
        || (first === 192 && second === 168) || (first === 100 && second >= 64 && second <= 127)) return false
    }
    return true
  }
  catch { return false }
}

export async function listReports(): Promise<ReportPage> {
  const response = await apiClient.get<{ data: ReportPage }>('/reports', { params: { page: 0, size: 50 } })
  return response.data.data
}
export async function getReport(id: string): Promise<ResearchReport> {
  return (await apiClient.get(`/reports/${encodeURIComponent(id)}`)).data.data
}
export async function createReport(command: CreateReportCommand): Promise<ResearchReport> {
  const response = await apiClient.post<{ data: ResearchReport }>('/reports', command)
  return response.data.data
}
export async function saveRunReport(runId: string): Promise<ResearchReport> {
  return (await apiClient.post<{ data: ResearchReport }>(`/runs/${encodeURIComponent(runId)}/report`)).data.data
}
export async function downloadReport(reportId: string, format: 'md' | 'pdf'): Promise<Blob> {
  const response = await apiClient.get<Blob>(`/reports/${reportId}/export.${format}`, {
    responseType: 'blob', timeout: 60_000,
  })
  return response.data
}
export async function listDeliveryChannels(): Promise<DeliveryChannel[]> {
  const response = await apiClient.get<{ data: DeliveryChannel[] }>('/delivery-channels')
  return response.data.data
}
export async function createDeliveryChannel(name: string, endpointUrl: string, enabled = true): Promise<DeliveryChannel> {
  const response = await apiClient.post<{ data: DeliveryChannel }>('/delivery-channels', { name, endpointUrl, enabled })
  return response.data.data
}
export async function updateDeliveryChannel(channel: DeliveryChannel, enabled: boolean): Promise<DeliveryChannel> {
  const response = await apiClient.put<{ data: DeliveryChannel }>(`/delivery-channels/${channel.id}`, {
    name: channel.name, endpointUrl: '', enabled,
  })
  return response.data.data
}
export async function deleteDeliveryChannel(channelId: string): Promise<void> {
  await apiClient.delete(`/delivery-channels/${channelId}`)
}
export async function enqueueReportDelivery(reportId: string, channelId: string): Promise<DeliveryRecord> {
  const response = await apiClient.post<{ data: DeliveryRecord }>(`/reports/${reportId}/deliveries`, { channelId })
  return response.data.data
}
export async function listReportDeliveries(): Promise<DeliveryPage> {
  const response = await apiClient.get<{ data: DeliveryPage }>('/report-deliveries', { params: { page: 0, size: 100 } })
  return response.data.data
}
export async function retryReportDelivery(deliveryId: string): Promise<DeliveryRecord> {
  const response = await apiClient.post<{ data: DeliveryRecord }>(`/report-deliveries/${deliveryId}/retry`)
  return response.data.data
}
