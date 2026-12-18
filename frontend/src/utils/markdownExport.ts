import type { InterviewDetail } from '../api/history';
import type { CoachRunResponse } from '../types/interviewCoach';

const exportDateFormat = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', dateStyle: 'medium', timeStyle: 'short',
});

function formatDate(value: string | null): string {
  if (!value) return '未记录';
  const date = new Date(value);
  return Number.isNaN(date.getTime()) ? '未记录' : `${exportDateFormat.format(date)}（北京时间）`;
}

function list(items: string[] | undefined, empty: string): string {
  return items?.length ? items.map(item => `- ${item.replace(/\r?\n/g, '\n  ')}`).join('\n') : empty;
}

export function markdownFilename(title: string, identifier: string): string {
  const safeIdentifier = identifier.replace(/[<>:"/\\|?*\x00-\x1f\x7f]/g, '_').slice(0, 100);
  return `${title}-${safeIdentifier || '未命名'}.md`;
}

export function buildCoachPlanMarkdown(run: CoachRunResponse): string {
  if (run.status !== 'SUCCEEDED' || !run.plan?.trim()) {
    throw new Error('暂无可导出的学习计划');
  }
  return [
    '# 面试复习计划',
    `- 面试会话：${run.sessionId}`,
    `- 生成时间：${formatDate(run.finishedAt || run.startedAt)}`,
    run.plan,
    '',
  ].join('\n\n');
}

export function buildInterviewMarkdown(interview: InterviewDetail): string {
  const score = (value: number | null | undefined) => value == null ? '未评分' : `${value} / 100`;
  const answers = [...(interview.answers || [])].sort((first, second) => first.questionIndex - second.questionIndex);
  const sections = [
    '# 面试评估报告',
    [
      `- 面试会话：${interview.sessionId}`,
      `- 题目数量：${interview.totalQuestions}`,
      `- 总分：${score(interview.overallScore)}`,
      `- 创建时间：${formatDate(interview.createdAt)}`,
      `- 完成时间：${formatDate(interview.completedAt)}`,
    ].join('\n'),
    '## 总体评价',
    interview.overallFeedback || '暂无总体评价',
    '## 表现优势',
    list(interview.strengths, '暂无优势记录'),
    '## 改进建议',
    list(interview.improvements, '暂无改进建议'),
    '## 问答记录',
  ];
  if (!answers.length) sections.push('暂无问答记录');
  for (const answer of answers) {
    sections.push(
      `### 第 ${answer.questionIndex + 1} 题`,
      `- 分类：${answer.category || '综合'}\n- 得分：${score(answer.score)}`,
      '#### 问题', answer.question || '未记录问题',
      '#### 你的回答', answer.userAnswer || '（未回答）',
      '#### AI 评价', answer.feedback || '暂无评价',
    );
    if (answer.referenceAnswer) sections.push('#### 参考答案', answer.referenceAnswer);
    if (answer.keyPoints?.length) sections.push('#### 参考要点', list(answer.keyPoints, ''));
  }
  return `${sections.join('\n\n')}\n`;
}

/** 从当前已加载结果生成 UTF-8 文件，不重新调用模型或上传报告。 */
export function downloadMarkdown(filename: string, content: string): void {
  const url = URL.createObjectURL(new Blob([content], { type: 'text/markdown;charset=utf-8' }));
  const anchor = document.createElement('a');
  try {
    anchor.href = url;
    anchor.download = filename;
    anchor.hidden = true;
    document.body.appendChild(anchor);
    anchor.click();
  } finally {
    anchor.remove();
    // 等浏览器接收下载任务后再释放，避免立即撤销导致文件读取失败。
    window.setTimeout(() => URL.revokeObjectURL(url), 1000);
  }
}
