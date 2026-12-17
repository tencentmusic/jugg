import { h } from 'vue'
import { inBrowser, type Theme } from 'vitepress'
import DefaultTheme from 'vitepress/theme'
import NotFound from './NotFound.vue'
import { resolveRedirect } from '../../scripts/redirect-rules.mjs'
import './style.css'
import './home.css'

const GA_ID = 'G-GNEQK6VECM'

declare global {
  interface Window {
    gtag?: (...args: unknown[]) => void
    __juggGaConfigured?: boolean
  }
}

export default {
  extends: DefaultTheme,
  Layout: () => {
    return h(DefaultTheme.Layout, null, {
      'not-found': () => h(NotFound)
    })
  },
  enhanceApp({ router, siteData }) {
    if (!inBrowser) return

    // Quick client-side redirect if hitting a legacy or missing route.
    // Only strip trailing slashes when serving 404.html so valid directory indexes never loop.
    const isInitialNotFound = document.title === '404 | Jugg Wiki'
    const target = resolveRedirect(window.location.pathname, siteData.value.base, {
      stripTrailingSlash: isInitialNotFound
    })
    if (target) {
      window.location.replace(target + window.location.search + window.location.hash)
      return
    }

    let isInitialRoute = true
    router.onAfterRouteChanged = (to) => {
      if (isInitialRoute) {
        isInitialRoute = false
        return
      }
      if (
        router.route.data.isNotFound &&
        resolveRedirect(to, siteData.value.base, { stripTrailingSlash: true })
      ) {
        return
      }
      window.gtag?.('config', GA_ID, { page_path: to })
    }

    window.addEventListener('click', (event) => {
      const target = event.target as HTMLElement | null
      const copyBtn = target?.closest('button.copy')
      if (copyBtn) {
        const pre = copyBtn.parentElement?.querySelector('pre')
        const codeText = pre?.textContent || ''
        const preview = codeText.trim().slice(0, 80)
        window.gtag?.('event', 'code_copy', {
          page_path: window.location.pathname,
          snippet_preview: preview
        })
      }
    }, true)
  }
} satisfies Theme
