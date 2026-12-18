import { useState } from 'react';
import { Download } from 'lucide-react';
import { downloadMarkdown } from '../utils/markdownExport';

interface MarkdownExportButtonProps {
  filename: string;
  label: string;
  getContent: () => string;
}

export default function MarkdownExportButton({ filename, label, getContent }: MarkdownExportButtonProps) {
  const [error, setError] = useState(false);

  const handleExport = () => {
    setError(false);
    try {
      downloadMarkdown(filename, getContent());
    } catch {
      setError(true);
    }
  };

  return (
    <div className="flex flex-col items-end gap-2">
      <button
        type="button"
        aria-label={label}
        onClick={handleExport}
        className="inline-flex items-center gap-2 rounded-lg border border-slate-200 bg-white px-3 py-2 text-sm font-medium text-slate-700 hover:bg-slate-50 dark:border-slate-600 dark:bg-slate-800 dark:text-slate-200 dark:hover:bg-slate-700"
      >
        <Download className="h-4 w-4" aria-hidden="true" /> 导出 MD
      </button>
      {error && <p role="alert" className="text-sm text-red-600 dark:text-red-400">导出失败，请重试。</p>}
    </div>
  );
}
