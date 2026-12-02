export const fixedAiContributions = ['writing', 'voice', 'production'] as const

export function releaseAiUses(uses: readonly string[]) {
  return uses.includes('artwork') ? [...fixedAiContributions, 'artwork'] : [...fixedAiContributions]
}
