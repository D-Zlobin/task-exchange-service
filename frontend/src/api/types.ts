import type { components } from './schema'

export type ErrorResponse = components['schemas']['ErrorResponse']
export type ExternalReadErrorResponse = components['schemas']['ExternalReadErrorResponse']
export type FieldError = components['schemas']['FieldError']
export type PageMeta = components['schemas']['PageMeta']
export type ExternalPageBase = components['schemas']['ExternalPageBase']

export interface Page<T> extends PageMeta {
  content: T[]
}

export interface ExternalPage<T> extends ExternalPageBase {
  content: T[]
}

export type QueryParamValue = string | number | boolean

export type QueryParams = Record<string, QueryParamValue | null | undefined>
