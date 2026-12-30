import type { Member } from '../types'

/** ランキングの表示文言（DESIGN.md §6: 絵文字は使わない） */
export function getRankingMedal(rank: number): string {
  return `${rank}位`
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
