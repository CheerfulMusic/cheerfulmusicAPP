// @vitest-environment jsdom
import { mount } from '@vue/test-utils'
import { expect, it } from 'vitest'
import DistributionAgreement from '../src/modules/distribution/DistributionAgreement.vue'
import type { Order } from '../src/modules/distribution/api'
import { embedsServiceAgreement, embedsServiceAuthorization, serviceAgreementVersion, serviceAuthorizationVersion } from '../src/modules/distribution/service-agreement'

it('uses one confirmed payment time for all three agreement dates and keeps it on later events', async () => {
  const created = { type: 'CREATED', at: '2026-11-27T00:00:00Z' }
  const paid = { type: 'PAID', at: '2026-11-27T07:15:30Z' }
  const pending = { draft: { applicant: '' }, events: [created] } as Order
  const wrapper = mount(DistributionAgreement, { props: { order: pending } })
  expect(wrapper.findAll('time')).toHaveLength(0)
  expect(wrapper.findAll('h4')).toHaveLength(10)
  await wrapper.setProps({ order: { ...pending, events: [created, paid, { type: 'REFUNDED', at: '2026-11-28T00:00:00Z' }] } })
  const dates = wrapper.findAll('time')
  expect(dates.map(date => date.attributes('datetime'))).toEqual(Array(3).fill(paid.at))
  expect(dates[0].text()).toContain('15:15:30')
})

it('uses the embedded text for this agreement version and leaves older versions separate', () => {
  expect(embedsServiceAgreement(serviceAgreementVersion)).toBe(true)
  expect(embedsServiceAgreement('preview-' + serviceAgreementVersion)).toBe(true)
  expect(embedsServiceAgreement('release-terms-v1')).toBe(false)
})

it('shows the original third section for the separate authorization confirmation', () => {
  const wrapper = mount(DistributionAgreement, { props: { rightsOnly: true } })
  expect(wrapper.findAll('h4').map(heading => heading.text())).toEqual(['3. Music Rights and Licensing'])
  expect(embedsServiceAuthorization(serviceAuthorizationVersion)).toBe(true)
})
