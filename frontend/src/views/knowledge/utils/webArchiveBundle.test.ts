import assert from 'node:assert/strict'
import test from 'node:test'
import JSZip from 'jszip'
import { bundleSavedWebPages } from './webArchiveBundle'

function relativeFile(path: string, content: string | Uint8Array): File {
  const name = path.split('/').pop() || path
  const file = new File([content as BlobPart], name)
  Object.defineProperty(file, 'webkitRelativePath', { value: `saved/${path}` })
  return file
}

test('bundles saved webpage with case-insensitive nested asset folder', async () => {
  const html = relativeFile('Page.HTML', '<html><body>hello</body></html>')
  const nestedImage = relativeFile('page_FILES/sub/diagram.JPG', new Uint8Array([1, 2, 3]))
  const style = relativeFile('page_FILES/style.css', 'body{}')
  const unrelated = relativeFile('other.txt', 'keep me')

  const { bundles, consumedFiles } = await bundleSavedWebPages([
    html,
    nestedImage,
    style,
    unrelated,
  ])

  assert.equal(bundles.length, 1)
  assert.equal(bundles[0].name, 'Page.zip')
  assert.equal(consumedFiles.has(html), true)
  assert.equal(consumedFiles.has(nestedImage), true)
  assert.equal(consumedFiles.has(style), true)
  assert.equal(consumedFiles.has(unrelated), false)

  const archive = await JSZip.loadAsync(await bundles[0].arrayBuffer())
  const names = Object.keys(archive.files)
    .filter(name => !name.endsWith('/'))
    .sort()
  assert.deepEqual(names, ['Page.HTML', 'page_FILES/sub/diagram.JPG'])
})

test('leaves files unchanged when no matching asset folder exists', async () => {
  const html = relativeFile('Page.html', '<html></html>')
  const image = relativeFile('images/pic.png', new Uint8Array([1]))
  const { bundles, consumedFiles } = await bundleSavedWebPages([html, image])
  assert.equal(bundles.length, 0)
  assert.equal(consumedFiles.size, 0)
})

test('deduplicates zip names across folders with the same page stem', async () => {
  const files = [
    relativeFile('a/page.html', '<html>a</html>'),
    relativeFile('a/page_files/pic.png', new Uint8Array([1])),
    relativeFile('b/page.html', '<html>b</html>'),
    relativeFile('b/page_files/pic.png', new Uint8Array([2])),
  ]
  const { bundles } = await bundleSavedWebPages(files)
  assert.deepEqual(bundles.map(b => b.name), ['page.zip', 'page_2.zip'])
})

test('detects images by magic bytes when saved with an unusual extension', async () => {
  const html = relativeFile('page.html', '<html></html>')
  const snifferImage = relativeFile(
    'page_files/asset.bin',
    new Uint8Array([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0, 0]),
  )
  const script = relativeFile('page_files/app.js', 'console.log(1)')
  const { bundles, consumedFiles } = await bundleSavedWebPages([html, snifferImage, script])
  assert.equal(bundles.length, 1)
  assert.equal(consumedFiles.has(snifferImage), true)
  const archive = await JSZip.loadAsync(await bundles[0].arrayBuffer())
  assert.ok(archive.file('page_files/asset.bin'))
  assert.equal(archive.file('page_files/app.js'), null)
})
