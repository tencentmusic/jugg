import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import test from 'node:test'
import { fileURLToPath } from 'node:url'
import vm from 'node:vm'
import {
  STATIC_REDIRECTS,
  buildInlineNotFoundRedirectScript,
  resolveRedirect
} from './redirect-rules.mjs'

const __dirname = path.dirname(fileURLToPath(import.meta.url))
const wikiRoot = path.resolve(__dirname, '..')

function pageExists(route) {
  const clean = route.replace(/^\/+|\/+$/g, '')
  if (!clean) return fs.existsSync(path.join(wikiRoot, 'index.md'))
  return (
    fs.existsSync(path.join(wikiRoot, `${clean}.md`)) ||
    fs.existsSync(path.join(wikiRoot, clean, 'index.md'))
  )
}

test('mirrors English shorthand redirects under zh/ and keeps all targets valid without collisions', () => {
  assert.equal(STATIC_REDIRECTS['zh/capabilities/source-compile'], 'zh/capabilities/compile/source-compile')
  assert.equal(STATIC_REDIRECTS['zh/concepts/const-ref'], 'zh/concepts/incremental-compile/const-ref')
  assert.equal(STATIC_REDIRECTS['zh/compile/source-compile'], 'zh/capabilities/compile/source-compile')
  assert.equal(STATIC_REDIRECTS['zh/deploy/code-swap'], 'zh/capabilities/deploy/code-swap')
  assert.equal(STATIC_REDIRECTS['zh/tools/cli'], 'zh/capabilities/tools/cli')

  for (const [from, to] of Object.entries(STATIC_REDIRECTS)) {
    assert.equal(pageExists(from), false, `redirect source collides with existing page: ${from}`)
    if (!to.startsWith('http://') && !to.startsWith('https://')) {
      assert.equal(pageExists(to), true, `redirect target does not exist: ${from} -> ${to}`)
      const cleanTo = to.replace(/\/+$/, '')
      assert.equal(
        to in STATIC_REDIRECTS || cleanTo in STATIC_REDIRECTS,
        false,
        `redirect target chains to another static redirect: ${from} -> ${to}`
      )
    }
  }
})

test('strips .md suffixes for leaf, index, and mirrored shorthand routes', () => {
  assert.equal(resolveRedirect('/jugg/guide/run.md', '/jugg/'), '/jugg/guide/run')
  assert.equal(resolveRedirect('/jugg/guide/index.md', '/jugg/'), '/jugg/guide/')
  assert.equal(resolveRedirect('/jugg/index.md', '/jugg/'), '/jugg/')
  assert.equal(resolveRedirect('/jugg/zh/index.md', '/jugg/'), '/jugg/zh/')
  assert.equal(
    resolveRedirect('/jugg/zh/capabilities/source-compile.md', '/jugg/'),
    '/jugg/zh/capabilities/compile/source-compile'
  )
})

test('strips trailing slash only in 404 context so valid directory pages never loop', () => {
  assert.equal(resolveRedirect('/jugg/guide/', '/jugg/'), null)
  assert.equal(resolveRedirect('/jugg/zh/', '/jugg/'), null)
  assert.equal(resolveRedirect('/jugg/guide/run/', '/jugg/'), null)

  assert.equal(resolveRedirect('/jugg/guide/run/', '/jugg/', { stripTrailingSlash: true }), '/jugg/guide/run')
  assert.equal(resolveRedirect('/jugg/does-not-exist/', '/jugg/', { stripTrailingSlash: true }), '/jugg/does-not-exist')
  assert.equal(resolveRedirect('/jugg/does-not-exist', '/jugg/', { stripTrailingSlash: true }), null)
  assert.equal(resolveRedirect('/jugg/', '/jugg/', { stripTrailingSlash: true }), null)
})

test('inline 404 head script redirects dynamic patterns before body paint and leaves real 404 visible', () => {
  const script = buildInlineNotFoundRedirectScript('/jugg/')

  function runAt(pathname, search = '', hash = '') {
    let replacedWith = null
    const docStyle = { visibility: '' }
    const sandbox = {
      location: {
        pathname,
        search,
        hash,
        replace(url) {
          replacedWith = url
        }
      },
      document: { documentElement: { style: docStyle } },
      setTimeout() {}
    }
    vm.runInNewContext(script, sandbox)
    return { replacedWith, visibility: docStyle.visibility }
  }

  assert.deepEqual(runAt('/jugg/guide/run/', '?a=1', '#top'), {
    replacedWith: '/jugg/guide/run?a=1#top',
    visibility: 'hidden'
  })
  assert.deepEqual(runAt('/jugg/guide/run.md'), {
    replacedWith: '/jugg/guide/run',
    visibility: 'hidden'
  })
  assert.deepEqual(runAt('/jugg/guide/index.md'), {
    replacedWith: '/jugg/guide/',
    visibility: 'hidden'
  })
  assert.deepEqual(runAt('/jugg/en/guide/run'), {
    replacedWith: '/jugg/guide/run',
    visibility: 'hidden'
  })
  assert.deepEqual(runAt('/jugg/does-not-exist'), {
    replacedWith: null,
    visibility: ''
  })
  assert.deepEqual(runAt('/jugg/'), {
    replacedWith: null,
    visibility: ''
  })
})
