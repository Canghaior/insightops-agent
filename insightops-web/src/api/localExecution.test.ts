import { afterEach, expect, it, vi } from 'vitest'
import { evidenceError } from './buildEvidence'
import { apiClient } from './client'
import { fetchLocalEvidence } from './localExecution'

afterEach(() => vi.restoreAllMocks())

it('returns the original ZIP on success', async () => {
  const data = new Blob(['zip'], { type: 'application/zip' })
  vi.spyOn(apiClient, 'get').mockResolvedValue({ data })
  expect(await fetchLocalEvidence('r', 't', 'id')).toBe(data)
})

it.each([
  ['{"detail":"累计补丁缺失"}', '累计补丁缺失'],
  ['invalid', '下载失败'],
  ['{"detail":42}', '下载失败'],
])('displays only a readable conflict reason for a failed ZIP download (%s)', async (raw, expected) => {
  const data = new Blob([raw], { type: 'application/problem+json' })
  const cause = { isAxiosError: true, response: { status: 409, data } }
  vi.spyOn(apiClient, 'get').mockRejectedValue(cause)
  await expect(fetchLocalEvidence('r', 't', 'id')).rejects.toBe(cause)
  expect(evidenceError(cause, '下载失败')).toBe(expected)
})
