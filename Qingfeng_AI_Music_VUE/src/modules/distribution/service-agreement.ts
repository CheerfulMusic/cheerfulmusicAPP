import type { Order } from './api'

export const serviceAgreementVersion = 'cheerful-distribution-2026-11-27'
export const serviceAuthorizationVersion = serviceAgreementVersion + '-rights'

export function embedsServiceAgreement(version?: string | null) {
  return version === serviceAgreementVersion || version === 'preview-' + serviceAgreementVersion
}

export function embedsServiceAuthorization(version: string) {
  return version === serviceAuthorizationVersion || version === 'preview-' + serviceAuthorizationVersion
}

export function agreementPaidAt(order?: Pick<Order, 'events'>) {
  return order?.events.find(event => event.type === 'PAID' || event.type === 'SIMULATED_PAID')?.at
}
