const mib = 1024 * 1024
const maxTextBytes = 32 * mib
const maxCompressedBytes = 6 * mib
const maxFiles = 10_000
const maxPathLength = 400
const excludedPaths = new Set([
  '.git', '.gradle', '.hg', '.idea', '.svn', '__pycache__', 'node_modules', 'target', 'build', 'dist',
  '.next', '.venv', 'coverage', '.ds_store',
])
const excludedNames = new Set(['.npmrc', '.pypirc', '.netrc', 'id_rsa', 'id_ed25519'])
const binaryOrKey = /\.(?:pem|key|p12|pfx|jks|keystore|class|jar|war|exe|dll|so|dylib|o|a|pdb|png|jpe?g|gif|webp|ico|bmp|pdf|zip|gz|xz|bz2|7z|rar|tar|woff2?|ttf|mp[34]|mov|webm)$/i

interface RepositoryFile { path: string; file: File }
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
    && !excludedNames.has(filename) && !binaryOrKey.test(filename)
    && !filename.endsWith('.env') && (!filename.startsWith('.env.') || filename.endsWith('.example'))
}

export function selectRepository(files: File[]): RepositorySelection {
  if (!files.length) throw new Error('请选择包含文件的项目根目录。')
  const selected: RepositoryFile[] = []
  let rootName = ''
  let total = 0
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
    total += file.size
    if (total > maxTextBytes || selected.length > maxFiles) {
      throw new Error('项目快照最多包含 10,000 个候选文本文件和 32 MiB 文本。')
    }
  }
  if (!selected.length) throw new Error('目录中没有可导入的源码或其他文本文件。')
  selected.sort((a, b) => a.path < b.path ? -1 : a.path === b.path ? 0 : 1)
  return { rootName, files: selected, ignored: files.length - selected.length }
}

export async function packRepository(selection: RepositorySelection): Promise<Blob> {
  if (typeof CompressionStream === 'undefined') {
    throw new Error('当前浏览器不支持项目快照压缩，请用新版 Chrome 或 Edge。')
  }
  const decoder = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true })
  const files: { path: string; content: string }[] = []
  for (const { path, file } of selection.files) {
    const bytes = await file.arrayBuffer()
    let content: string
    try {
      content = decoder.decode(bytes)
    } catch {
      continue
    }
    if (!hasControlCharacters(content, true)) files.push({ path, content })
  }
  if (!files.length) throw new Error('这些文件里没有可读取的 UTF-8 文本。')
  const serialized = new Blob([JSON.stringify(files)], { type: 'application/json' })
  if (serialized.size > maxTextBytes) throw new Error('项目文本快照超过 32 MiB。')
  const compressed = await new Response(serialized.stream().pipeThrough(new CompressionStream('gzip'))).blob()
  if (compressed.size > maxCompressedBytes) throw new Error('项目压缩包超过 6 MiB。')
  return compressed
}
