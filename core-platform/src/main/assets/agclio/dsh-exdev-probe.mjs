// Explicitly invoked by Agclio's test-package preparation action. It writes
// only known fixture names in the unique app-owned directory on the shared mount.
import assert from 'node:assert/strict'
import { link, open, readFile, rm } from 'node:fs/promises'
import { basename, dirname, join } from 'node:path'
import { pathToFileURL } from 'node:url'

const [dir, entry] = process.argv.slice(2)
assert.equal(dirname(dir), '/opt/agclio/agent-data')
assert.match(basename(dir), /^\.dsh-exdev-qa-[A-Za-z0-9_-]+$/)
assert.equal(process.platform, 'linux')
assert.equal(process.arch, 'arm64')
assert.ok(process.report.getReport().header.glibcVersionRuntime)
const [major, minor, patch] = process.versions.node.split('.').map(Number)
assert.ok((major === 24 && (minor > 22 || (minor === 22 && patch >= 3))) ||
  major > 26 || (major === 26 && (minor > 13 || (minor === 13 && patch >= 1))))
await import(pathToFileURL(entry).href)
const {tryPublishSameDirectoryAfterExdev} = await import(pathToFileURL(join(dirname(entry),'linux-publish.js')).href)
const officialOriginal = join(dir,'fixture-link.tmp')
const tmp = join(dir,'fixture-source.tmp')
const final = join(dir,'fixture-final.zstd')
const other = join(dir,'fixture-losing.tmp')
const err = {code:'EXDEV'}
const fsyncWrite = async (path, payload) => {
  const fd = await open(path,'wx',0o600)
  try { await fd.writeFile(payload); await fd.sync() }
  finally { await fd.close() }
}
await fsyncWrite(officialOriginal,'official-link-fixture')
let probeErr = null
try { await link(officialOriginal,final) }
catch (e) { probeErr=e; assert.equal(e.code,'EXDEV') }
if (probeErr === null) await rm(final)
await fsyncWrite(tmp,'winner')
assert.equal(await tryPublishSameDirectoryAfterExdev(tmp,final,probeErr ?? err),true)
await fsyncWrite(other,'not-a-replacement')
await assert.rejects(tryPublishSameDirectoryAfterExdev(other,final,err),{code:'EEXIST'})
assert.equal(await readFile(final,'utf8'),'winner')
const root = await open(dir,'r')
try { await root.sync() }
finally { await root.close() }
console.log('AGCLIO_DSH_EXDEV_QA_OK')
