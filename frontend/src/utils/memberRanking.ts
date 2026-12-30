import type { Member } from '../types'

/**
 * ランキングメダルを取得
 */
export function getRankingMedal(rank: number): string {
  switch (rank) {
    case 1:
      return '🥇'
    case 2:
      return '🥈'
    case 3:
      return '🥉'
    default:
      return `${rank}`
  }
}

/**
 * メンバーのランキングを計算（ポイント順）
 */
export function calculateMemberRank(members: Member[], memberId: string | undefined): number | null {
  if (!memberId) return null
  const rankedMembers = [...members].sort((a, b) => b.todayEarnedPoint - a.todayEarnedPoint)
  const rankIndex = rankedMembers.findIndex((m) => m.id === memberId)
  return rankIndex >= 0 ? rankIndex + 1 : null
}
