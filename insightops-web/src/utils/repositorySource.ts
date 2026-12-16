const maxBatchBytes = 2 * 1024 * 1024
const maxBatchParts = 256
const maxPartCharacters = 128 * 1024
const maxPathLength = 400
const excludedPaths = new Set([
  '.git', '.gradle', '.hg', '.idea', '.svn', '__pycache__', 'node_modules', 'target', 'build', 'dist',
  '.work', '.pytest_cache', '.ruff_cache', '.mypy_cache', '.tox', '.cache', '.next', '.venv', 'coverage', '.ds_store',
])
const excludedNames = new Set(['.npmrc', '.pypirc', '.netrc', 'id_rsa', 'id_ed25519'])
const binaryOrKey = /\.(?:pem|key|p12|pfx|jks|keystore|class|jar|war|exe|dll|so|dylib|o|a|pdb|png|jpe?g|gif|webp|ico|bmp|pdf|zip|gz|xz|bz2|7z|rar|tar|woff2?|ttf|mp[34]|mov|webm)$/i
const generatedLog = /\.log(?:\.\d[\d.-]*)?$/

interface RepositoryFile { path: string; file: File }
interface FilePart { path: string; index: number; last: boolean; content: string }
export interface RepositorySelection {
  rootName: string
  files: RepositoryFile[]
  ignored: number
}

function validSegment(segment: string) {
  return !!segment.trim() && segment !== '.' && segment !== '..'
    && !/[:\\/]/.test(segment) && !hasControlCharacters(segment)
}

function hasControlCharacters(value: string, allowWhitespace = false) {
  for (let index = 0; index < value.length; index++) {
    const code = value.charCodeAt(index)
    if (code >= 127 && code <= 159) return true
    if (code < 32 && !(allowWhitespace && [9, 10, 12, 13].includes(code))) return true
  }
  return false
}

function included(parts: string[], name: string) {
  const filename = name.toLowerCase()
  return !parts.some(part => excludedPaths.has(part.toLowerCase()))
    && !excludedNames.has(filename) && !binaryOrKey.test(filename) && !generatedLog.test(filename)
    && !filename.endsWith('.env') && (!filename.startsWith('.env.') || filename.endsWith('.example'))
}

export function selectRepository(files: File[]): RepositorySelection {
  if (!files.length) throw new Error('请选择包含文件的项目根目录。')
  const selected: RepositoryFile[] = []
  let rootName = ''
  for (const file of files) {
    const [root, ...parts] = file.webkitRelativePath.split('/')
    if (!root || !validSegment(root) || root.length > 160 || !parts.length
        || (rootName && rootName !== root)) {
      throw new Error('请选择一个项目根目录。')
    }
    rootName = root
    if (!included(parts, file.name)) continue
    const path = parts.join('/')
    if (path.length > maxPathLength || !parts.every(validSegment)) {
      throw new Error('项目里有超长或无法导入的文件路径。')
    }
    selected.push({ path, file })
  }
  if (!selected.length) throw new Error('目录中没有可导入的源码或其他文本文件。')
  selected.sort((a, b) => a.path < b.path ? -1 : a.path === b.path ? 0 : 1)
  return { rootName, files: selected, ignored: files.length - selected.length }
}

class InvalidRepositoryText extends Error {}

async function* decodeText(file: File): AsyncGenerator<string> {
  const reader = file.stream().getReader()
  const decoder = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true })
  let carriedReturn = ''
  try {
    while (true) {
      const { value, done } = await reader.read()
      let decoded: string
      try {
        decoded = decoder.decode(value, { stream: !done })
      } catch {
        throw new InvalidRepositoryText()
      }
      let text = carriedReturn + decoded
      carriedReturn = ''
      if (!done && text.endsWith('\r')) {
        text = text.slice(0, -1)
        carriedReturn = '\r'
      }
      if (text) yield text.replace(/\r\n?/g, '\n')
      if (done) return
    }
  } finally {
    await reader.cancel().catch(() => undefined)
    reader.releaseLock()
  }
}

async function* fileParts({ path, file }: RepositoryFile): AsyncGenerator<FilePart> {
  if (file.size <= maxPartCharacters) {
    const bytes = await file.arrayBuffer()
    let decoded: string
    try {
      decoded = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true }).decode(bytes)
    } catch {
      return
    }
    if (!hasControlCharacters(decoded, true)) {
      yield { path, index: 0, last: true, content: decoded.replace(/\r\n?/g, '\n') }
    }
    return
  }

  // Validate before uploading any part, so a binary or invalid UTF-8 file cannot leave an unfinished file.
  try {
    for await (const chunk of decodeText(file)) {
      if (hasControlCharacters(chunk, true)) return
    }
  } catch (reason) {
    if (reason instanceof InvalidRepositoryText) return
    throw reason
  }
  let index = 0
  let previous: string | undefined
  for await (const chunk of decodeText(file)) {
    for (let start = 0; start < chunk.length;) {
      let end = Math.min(start + maxPartCharacters, chunk.length)
      const code = chunk.charCodeAt(end - 1)
      if (end < chunk.length && code >= 0xd800 && code <= 0xdbff) end--
      if (previous !== undefined) yield { path, index: index++, last: false, content: previous }
      previous = chunk.slice(start, end)
      start = end
    }
  }
  yield { path, index, last: true, content: previous ?? '' }
}

export async function* repositoryBatches(selection: RepositorySelection): AsyncGenerator<Blob> {
  const encoder = new TextEncoder()
  let entries: string[] = []
  let batchBytes = 2
  for (const candidate of selection.files) {
    try {
      for await (const part of fileParts(candidate)) {
        const serialized = JSON.stringify(part)
        const bytes = encoder.encode(serialized).length + 1
        if (entries.length === maxBatchParts || batchBytes + bytes > maxBatchBytes) {
          yield new Blob(['[', entries.join(','), ']'], { type: 'application/json' })
          entries = []
          batchBytes = 2
        }
        entries.push(serialized)
        batchBytes += bytes
      }
    } catch (cause) {
      if (!(cause instanceof DOMException || cause instanceof TypeError)) throw cause
      throw new Error(`无法读取文件「${candidate.path}」。请重新选择项目目录后重试。`, { cause })
    }
  }
  if (entries.length) yield new Blob(['[', entries.join(','), ']'], { type: 'application/json' })
}
