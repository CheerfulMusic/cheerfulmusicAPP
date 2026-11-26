import { distributionApi, type Order, type Platform } from './api'

export interface VersionPlatformStatus {
  order: Order
  platform: Platform
  live: boolean
}

export async function readVersionPlatformStatuses(workId: string, active: () => boolean) {
  const byAsset = new Map<string, Map<string, VersionPlatformStatus>>()
  for (let page = 0; active(); page++) {
    const orders = await distributionApi.list(page)
    if (!active()) break
    for (const order of orders) {
      if (order.recording.workId !== workId) continue
      const assetId = order.recording.assetId
      const platforms = byAsset.get(assetId) ?? new Map<string, VersionPlatformStatus>()
      byAsset.set(assetId, platforms)
      for (const platform of order.platforms) {
        const live = order.review === 'APPROVED' && platform.progress === 'LIVE'
        const previous = platforms.get(platform.id)
        if (!previous || (live && !previous.live)) platforms.set(platform.id, { order, platform, live })
      }
    }
    if (orders.length < 20) break
  }
  return new Map([...byAsset].map(([asset, platforms]) => [asset, [...platforms.values()]]))
}
