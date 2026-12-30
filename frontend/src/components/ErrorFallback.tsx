import { Button } from './ui/Button'

/**
 * エラー発生時に表示するフォールバックUI
 */
export function ErrorFallback({
  error,
  onReset,
}: {
  error: Error | null
  onReset: () => void
}) {
  return (
    <div className="min-h-screen bg-dark-950 flex items-center justify-center p-4">
      <div className="bg-dark-900 border border-dark-700 rounded-2xl p-6 max-w-md w-full text-center">
        <div className="w-16 h-16 bg-red-500/20 rounded-full flex items-center justify-center mx-auto mb-4">
          <svg
            className="w-8 h-8 text-red-400"
            fill="none"
            viewBox="0 0 24 24"
            stroke="currentColor"
          >
            <path
              strokeLinecap="round"
              strokeLinejoin="round"
              strokeWidth={2}
              d="M12 9v2m0 4h.01m-6.938 4h13.856c1.54 0 2.502-1.667 1.732-3L13.732 4c-.77-1.333-2.694-1.333-3.464 0L3.34 16c-.77 1.333.192 3 1.732 3z"
            />
          </svg>
        </div>
        <h2 className="text-xl font-bold text-white mb-2">
          エラーが発生しました
        </h2>
        <p className="text-white/60 mb-4">
          申し訳ありません。予期しないエラーが発生しました。
        </p>
        {error && (
          <details className="text-left mb-4">
            <summary className="text-sm text-white/40 cursor-pointer hover:text-white/60">
              エラー詳細
            </summary>
            <pre className="mt-2 p-3 bg-dark-800 rounded-lg text-xs text-red-400 overflow-auto max-h-32">
              {error.message}
            </pre>
          </details>
        )}
        <div className="flex gap-3">
          <Button
            variant="secondary"
            className="flex-1"
            onClick={() => window.location.reload()}
          >
            ページを再読み込み
          </Button>
          <Button variant="primary" className="flex-1" onClick={onReset}>
            再試行
          </Button>
        </div>
      </div>
    </div>
  )
}
