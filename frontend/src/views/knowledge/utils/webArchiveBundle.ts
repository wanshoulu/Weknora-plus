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
  'svg',
  'ico',
  'avif',
  // Zhihu's "save as webpage" stores some CDN images with a `.image` suffix.
  'image',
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
  return dirs.some(part => part.endsWith('_files'))
}

export async function bundleSavedWebPages(files: File[]): Promise<SavedWebPageBundles> {
  const consumedFiles = new Set<File>()
  const bundles: File[] = []

  const entries: ArchiveEntry[] = files.map(file => ({
    file,
    relPath: normalizeRelPath(file),
  }))

  const buckets = new Map<string, ArchiveEntry[]>()
  for (const entry of entries) {
    const dir = pathDirname(entry.relPath)
    const bucket = buckets.get(dir)
    if (bucket) bucket.push(entry)
    else buckets.set(dir, [entry])
  }

  const htmlEntries = entries.filter(entry => {
    const name = pathBasename(entry.relPath)
    return isHtmlFile(name) && !isInsideAssetDir(entry.relPath)
  })

  for (const htmlEntry of htmlEntries) {
    const htmlName = pathBasename(htmlEntry.relPath)
    const stem = htmlName.replace(/\.(html?|HTML?)$/, '')
    const dir = pathDirname(htmlEntry.relPath)
    const assetDir = dir ? `${dir}/${stem}_files` : `${stem}_files`
    const assetEntries = buckets.get(assetDir)
    if (!assetEntries || assetEntries.length === 0) continue

    const imageEntries = assetEntries.filter(entry =>
      WEB_ARCHIVE_EXTENSIONS.has(getFileExt(entry.file)),
    )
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
      const zipName = `${stem || 'webpage'}.zip`
      bundles.push(new File([blob], zipName, { type: 'application/zip' }))
      consumedFiles.add(htmlEntry.file)
      for (const assetEntry of assetEntries) consumedFiles.add(assetEntry.file)
    } catch {
      // Packaging failed: leave these files for the regular upload path.
    }
  }

  return { bundles, consumedFiles }
}
