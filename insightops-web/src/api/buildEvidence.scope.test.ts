import { describe, expect, it } from 'vitest'
import { describeModule, type BuildModule } from './buildEvidence'

const module: BuildModule = {
  path: 'example', projectName: 'Example', selected: true, state: 'FAILURE',
  counts: { passed: 2, failures: 0, skipped: 0, errors: 0 },
  surefireCounts: { passed: 2, failures: 1, skipped: 0, errors: 0 },
}
describe('module evidence coverage', () => {
  it('reports a missing failure separately from the XML', () => {
    const text = describeModule(module)
    expect(text).toContain('覆盖不一致')
    expect(text).toContain('XML 通过 2，断言失败 0')
    expect(text).toContain('Surefire 日志通过 2，失败 1')
  })
  it('keeps missing XML distinct from no observed tests and legacy data', () => {
    expect(describeModule({ ...module, counts: null })).toContain('未取得模块 XML')
    expect(describeModule({ ...module, counts: null })).toContain('覆盖不一致')
    expect(describeModule({ ...module, surefireCounts: undefined })).not.toContain('覆盖不一致')
    expect(describeModule({ ...module, surefireCounts: module.counts })).not.toContain('覆盖不一致')
  })
})
