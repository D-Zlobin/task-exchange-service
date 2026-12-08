import type { SortSpec } from './sort'
import { toggleSort } from './sort'

export function SortableTh({
  field,
  label,
  sort,
  onSortChange,
}: {
  field: string
  label: string
  sort: SortSpec
  onSortChange: (sort: SortSpec) => void
}) {
  const active = sort.field === field
  const ariaSort = active ? (sort.direction === 'asc' ? 'ascending' : 'descending') : undefined
  return (
    <th aria-sort={ariaSort}>
      <button
        type="button"
        className={active ? 'sort-button sort-button--active' : 'sort-button'}
        onClick={() => onSortChange(toggleSort(sort, field))}
      >
        {label}
        {active ? (sort.direction === 'asc' ? ' ↑' : ' ↓') : ''}
      </button>
    </th>
  )
}
