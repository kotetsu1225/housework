import { describe, it, expect, vi } from 'vitest'
import { render, screen, fireEvent } from '@testing-library/react'
import { TodayTaskCard } from '../TodayTaskCard'
import type { TodayTaskDto } from '../../../api/dashboard'

const task: TodayTaskDto = {
  taskExecutionId: 'execution-1',
  taskDefinitionId: 'definition-1',
  taskName: '家事をする',
  taskDescription: null,
  scheduledStartTime: '2026-01-01T08:00:00+09:00',
  scheduledEndTime: '2026-01-01T08:15:00+09:00',
  scope: 'FAMILY',
  scheduleType: 'RECURRING',
  status: 'NOT_STARTED',
  ownerMemberId: null,
  assigneeMemberIds: [],
  assigneeMemberNames: [],
  scheduledDate: '2026-01-01',
  point: 15,
  frozenPoint: null,
}

describe('TodayTaskCardのタスク表示契約', () => {
  it('未着手は定義のポイント・担当者未設定の注意・タスク選択を維持する', () => {
    const onClick = vi.fn()
    render(<TodayTaskCard task={task} members={[]} onClick={onClick} />)
    expect(screen.getByLabelText('未着手')).toBeInTheDocument()
    expect(screen.getByText('15pt')).toBeInTheDocument()
    expect(screen.getByText('担当者がいません')).toBeInTheDocument()
    fireEvent.click(screen.getByRole('button'))
    expect(onClick).toHaveBeenCalledWith(task)
  })

  it.each(['IN_PROGRESS', 'COMPLETED'] as const)('%sは現在の定義ではなく確定済みポイントを表示する', (status) => {
    render(<TodayTaskCard task={{ ...task, status, frozenPoint: 10 }} members={[]} onClick={vi.fn()} />)
    expect(screen.getByLabelText(status === 'COMPLETED' ? '完了' : '進行中')).toBeInTheDocument()
    expect(screen.getByText(status === 'COMPLETED' ? '+10pt' : '10pt')).toBeInTheDocument()
    expect(screen.queryByText('15pt')).not.toBeInTheDocument()
  })
})
