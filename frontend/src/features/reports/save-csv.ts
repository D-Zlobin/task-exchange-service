import type { CsvDownload } from './api'

/**
 * Скачивает Blob как файл через временную object-ссылку и скрытую ссылку с
 * атрибутом download; ссылка отзывается сразу после клика.
 */
export function saveCsvBlob(download: CsvDownload): void {
  const url = URL.createObjectURL(download.blob)
  try {
    const anchor = document.createElement('a')
    anchor.href = url
    anchor.download = download.filename
    document.body.appendChild(anchor)
    anchor.click()
    anchor.remove()
  } finally {
    URL.revokeObjectURL(url)
  }
}