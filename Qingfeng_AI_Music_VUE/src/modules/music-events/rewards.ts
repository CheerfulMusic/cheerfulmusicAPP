export interface SummitReward {
  state: 'HIDDEN' | 'PENDING' | 'CLOSED' | 'SOLD_OUT' | 'AWARDED' | 'CLAIMED'
  id: string | null
  badgeNumber: string | null
  workId: string | null
  songTitle: string | null
  awardedAt: string | null
  claimedAt: string | null
  acknowledged: boolean
  claimOpen: boolean
}
