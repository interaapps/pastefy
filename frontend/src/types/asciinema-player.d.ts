declare module 'asciinema-player' {
  export function create(
    source: string,
    element: HTMLElement | null,
    options?: Record<string, unknown>,
  ): unknown
}
