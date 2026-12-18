import JSZip from 'jszip'

// "Webpage, complete" saves an HTML file next to a sibling `<page>_files/`
// directory holding the page assets. Uploading the folder as separate
// documents loses that relationship, so each page is packed back into a ZIP
// (HTML + referenced images) which the backend web-archive parser understands.
const WEB_ARCHIVE_EXTENSIONS = new Set([
  'jpg',
  'jpeg',
  'png',
  'gif',
  'webp',
  'bmp',
  'tif',
  'tiff',
  'jfif',
  'apng',
  'svg',
  'ico',
  'avif',
  // Zhihu's "save as webpage" stores some CDN images with a `.image` suffix.
  'image',
])

const NON_IMAGE_EXTENSIONS = new Set([
  'js',
  'mjs',
  'cjs',
  'css',
  'json',
  'map',
  'xml',
  'txt',
  'md',
  'woff',
  'woff2',
  'ttf',
  'otf',
  'eot',
  'pdf',
  'zip',
  'mp3',
  'wav',
  'mp4',
  'webm',
])

interface ArchiveEntry {
  file: File
  relPath: string
}

function getFileExt(file: File): string {
  const dot = file.name.lastIndexOf('.')
  return dot < 0 ? '' : file.name.substring(dot + 1).toLowerCase()
}

export interface SavedWebPageBundles {
  bundles: File[]
  consumedFiles: Set<File>
}

function normalizeRelPath(file: File): string {
  const raw = (file as File & { webkitRelativePath?: string }).webkitRelativePath || file.name
  const parts = raw.replace(/\\/g, '/').split('/').filter(Boolean)
  // webkitRelativePath starts with the selected folder's name; drop it so the
  // archive root matches the page's relative `./<page>_files/...` references.
  return parts.length > 1 ? parts.slice(1).join('/') : parts[0] || file.name
}

function pathDirname(path: string): string {
  const idx = path.lastIndexOf('/')
  return idx < 0 ? '' : path.slice(0, idx)
}

function pathBasename(path: string): string {
  const idx = path.lastIndexOf('/')
  return idx < 0 ? path : path.slice(idx + 1)
}

function isHtmlFile(name: string): boolean {
  const dot = name.lastIndexOf('.')
  const ext = dot < 0 ? '' : name.substring(dot + 1).toLowerCase()
  return ext === 'html' || ext === 'htm'
}

function isInsideAssetDir(relPath: string): boolean {
  const dirs = relPath.split('/').slice(0, -1)
  return dirs.some(part => part.toLowerCase().endsWith('_files'))
}

function sniffImageMagic(head: Uint8Array): boolean {
  if (head.length >= 8 && head[0] === 0x89 && head[1] === 0x50 && head[2] === 0x4e && head[3] === 0x47) return true
  if (head.length >= 3 && head[0] === 0xff && head[1] === 0xd8 && head[2] === 0xff) return true
  if (head.length >= 6 && head[0] === 0x47 && head[1] === 0x49 && head[2] === 0x46) return true
  if (head.length >= 12 && head[0] === 0x52 && head[1] === 0x49 && head[2] === 0x46 && head[3] === 0x46 &&
      head[8] === 0x57 && head[9] === 0x45 && head[10] === 0x42 && head[11] === 0x50) return true
  if (head.length >= 2 && head[0] === 0x42 && head[1] === 0x4d) return true
  if (head.length >= 4 && ((head[0] === 0x49 && head[1] === 0x49 && head[2] === 0x2a && head[3] === 0x00) ||
      (head[0] === 0x4d && head[1] === 0x4d && head[2] === 0x00 && head[3] === 0x2a))) return true
  if (head.length >= 12 && head[4] === 0x66 && head[5] === 0x74 && head[6] === 0x79 && head[7] === 0x70) return true
  const text = new TextDecoder('utf-8', { fatal: false }).decode(head).trimStart().toLowerCase()
  return text.startsWith('<svg') || (text.startsWith('<?xml') && text.includes('<svg'))
}

async function isImageAsset(file: File): Promise<boolean> {
  const ext = getFileExt(file)
  if (WEB_ARCHIVE_EXTENSIONS.has(ext)) return true
  if (NON_IMAGE_EXTENSIONS.has(ext) || file.size === 0 || file.size > 20 * 1024 * 1024) return false
  try {
    return sniffImageMagic(new Uint8Array(await file.slice(0, 64).arrayBuffer()))
  } catch {
    return false
  }
}

export async function bundleSavedWebPages(files: File[]): Promise<SavedWebPageBundles> {
  const consumedFiles = new Set<File>()
  const bundles: File[] = []
  const usedZipNames = new Set<string>()

  const entries: ArchiveEntry[] = files.map(file => ({
    file,
    relPath: normalizeRelPath(file),
  }))

  const htmlEntries = entries.filter(entry => {
    const name = pathBasename(entry.relPath)
    return isHtmlFile(name) && !isInsideAssetDir(entry.relPath)
  })

  for (const htmlEntry of htmlEntries) {
    const htmlName = pathBasename(htmlEntry.relPath)
    const stem = htmlName.replace(/\.html?$/i, '')
    const dir = pathDirname(htmlEntry.relPath)
    const assetDir = dir ? `${dir}/${stem}_files` : `${stem}_files`
    const assetPrefix = `${assetDir}/`.toLowerCase()
    // Some browsers/OSes change the casing of the saved `_files` folder; match
    // case-insensitively and include assets in nested subdirectories.
    const assetEntries = entries.filter(entry =>
      entry.relPath.toLowerCase().startsWith(assetPrefix),
    )
    if (assetEntries.length === 0) continue

    const imageEntries: ArchiveEntry[] = []
    for (const entry of assetEntries) {
      if (await isImageAsset(entry.file)) imageEntries.push(entry)
    }
    if (imageEntries.length === 0) continue

    try {
      const zip = new JSZip()
      zip.file(htmlEntry.relPath, await htmlEntry.file.arrayBuffer())
      for (const imageEntry of imageEntries) {
        zip.file(imageEntry.relPath, await imageEntry.file.arrayBuffer())
      }
      const blob = await zip.generateAsync({
        type: 'blob',
        compression: 'DEFLATE',
        compressionOptions: { level: 6 },
      })
      const baseName = stem || 'webpage'
      let zipName = `${baseName}.zip`
      let suffix = 2
      while (usedZipNames.has(zipName)) {
        zipName = `${baseName}_${suffix}.zip`
        suffix += 1
      }
      usedZipNames.add(zipName)
      bundles.push(new File([blob], zipName, { type: 'application/zip' }))
      consumedFiles.add(htmlEntry.file)
      for (const assetEntry of assetEntries) consumedFiles.add(assetEntry.file)
    } catch {
      // Packaging failed: leave these files for the regular upload path.
    }
  }

  return { bundles, consumedFiles }
}
