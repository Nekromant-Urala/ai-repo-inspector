import { AnalysisReport, CheckResponse, CustomCriterion } from '../app/core/check.models';

export const repo = 'https://github.com/team/project';
export const criterion: CustomCriterion = {
  name: 'Документация', scale: '0 или 100', description: 'Файл: README.md',
};

export function check(id: number, sourceValue = repo): CheckResponse {
  return { id, status: 'PENDING', sourceType: 'GIT_URL', sourceValue };
}

export function report(checkId: number, value = repo): AnalysisReport {
  return {
    checkId,
    source: { type: 'GIT_URL', value },
    overallScore: 82.5,
    criteria: [{
      criterionId: 'readme', criterionName: 'README', score: 82.5, summary: 'Есть описание',
      findings: [
        { severity: 'WARNING', message: 'Уточните версию', file: 'README.md', line: 12 },
        { severity: 'INFO', message: 'Есть инструкция запуска' },
      ],
    }],
  };
}
