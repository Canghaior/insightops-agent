import { describe, expect, it, vi } from 'vitest'

import { repositoryBatches, selectRepository } from './repositorySource'

function projectFile(path: string, content = 'project text') {
  const file = new File([content], path.split('/').at(-1)!)
  Object.defineProperty(file, 'webkitRelativePath', { value: `demo/${path}` })
  return file
}

describe('repository imports of a running project', () => {
  it('leaves runtime logs outside the snapshot and includes the build manifest and sources', async () => {
    const selection = selectRepository([
      projectFile('.work/runs/result.json'), projectFile('backend/.pytest_cache/a'),
      projectFile('logs/runtime.log'), projectFile('logs/runtime.log.2026-11-27'),
      projectFile('pom.xml'), projectFile('src/Order.java'),
    ])
    expect(selection.ignored).toBe(4)
    const batch = await repositoryBatches(selection).next()
    expect(JSON.parse(await batch.value!.text()).map((part: { path: string }) => part.path))
      .toEqual(['pom.xml', 'src/Order.java'])
  })

  it('identifies an unreadable source instead of skipping it or showing a raw browser error', async () => {
    const source = projectFile('src/Order.java')
    vi.spyOn(source, 'arrayBuffer').mockRejectedValue(new DOMException('network error', 'NetworkError'))
    const batch = repositoryBatches(selectRepository([source]))
    await expect(batch.next()).rejects.toThrow('无法读取文件「src/Order.java」')
  })
})
