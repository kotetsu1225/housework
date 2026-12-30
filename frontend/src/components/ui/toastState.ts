import { createContext, useContext } from 'react'

/** Toast通知のバリアント */
export type ToastVariant = 'success' | 'error' | 'warning' | 'info'

/** Toast通知の型定義 */
export interface Toast {
  id: string
  message: string
  variant: ToastVariant
}

/** Toastコンテキストの型定義 */
interface ToastContextType {
  toasts: Toast[]
  showToast: (message: string, variant?: ToastVariant) => void
  removeToast: (id: string) => void
}

export const ToastContext = createContext<ToastContextType | null>(null)

/**
 * Toast通知を表示するためのカスタムフック
 *
 * @example
 * ```tsx
 * const { showToast } = useToast()
 *
 * const handleSave = async () => {
 *   try {
 *     await saveData()
 *     showToast('保存しました', 'success')
 *   } catch {
 *     showToast('保存に失敗しました', 'error')
 *   }
 * }
 * ```
 */
export function useToast() {
  const context = useContext(ToastContext)
  if (!context) {
    throw new Error('useToast must be used within a ToastProvider')
  }
  return context
}
