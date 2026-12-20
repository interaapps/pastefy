import hljsCore from 'highlight.js/lib/core'
export const hljs = hljsCore

const escapeHtml = (str: string) => {
  return str
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#039;')
}

// Languages are registered by side-effect imports in highlight-imports.ts, which
// run before any component calls highlight(). Cache the set lazily on first use
// instead of rebuilding it (three listLanguages() calls) for every paste.
let knownLanguages: Set<string> | undefined

function isKnownLanguage(lang: string): boolean {
  if (!knownLanguages) knownLanguages = new Set(hljs.listLanguages())
  return knownLanguages.has(lang)
}

export function highlight(contents: string, lang?: string, maxLength = 25000): string {
  if (contents.length < maxLength) {
    if (lang && isKnownLanguage(lang)) {
      return hljs.highlight(contents, {
        language: lang,
      }).value
    } else if (contents.length < 25000) {
      // Detecting a language is expensive, so only do it for small files
      return hljs.highlightAuto(contents).value
    }
  }

  return escapeHtml(contents)
}
