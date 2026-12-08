import { useState } from 'react'
import { toApiError, type ApiError } from '../../api/client'
import { fetchExecutionReportCsv, type ExecutionReportFilter } from './api'
import { saveCsvBlob } from './save-csv'

/**
 * Выгрузка CSV с теми же областью и фильтрами, что показанный отчёт.
 * Повторный клик до ответа сервера не отправляет второй запрос. Ошибка
 * экспорта показывается отдельно от ошибки чтения отчёта и не скрывает уже
 * загруженные данные.
 */
export function CsvExport({ filter }: { filter: ExecutionReportFilter }) {
  const [exporting, setExporting] = useState(false)
  const [error, setError] = useState<ApiError | null>(null)

  async function handleExport() {
    if (exporting) {
      return
    }
    setExporting(true)
    setError(null)
    try {
      const download = await fetchExecutionReportCsv(filter)
      saveCsvBlob(download)
    } catch (failure) {
      setError(toApiError(failure))
    } finally {
      setExporting(false)
    }
  }

  return (
    <div className="execution-report__export">
      <button
        type="button"
        className="task-list__button"
        onClick={() => void handleExport()}
        disabled={exporting}
      >
        {exporting ? 'Выгрузка…' : 'Выгрузить CSV'}
      </button>
      {error ? (
        <div className="execution-report__export-error" role="alert">
          <p className="execution-report__export-error-title">Не удалось выгрузить CSV</p>
          <p className="execution-report__export-error-message">
            {error.kind === 'network' ? 'Проверьте соединение и повторите попытку.' : error.message}
          </p>
          {error.code ? <p className="state__code">Код ошибки: {error.code}</p> : null}
        </div>
      ) : null}
    </div>
  )
}