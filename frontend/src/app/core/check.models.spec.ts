import { check, repo, report } from '../../testing/check-data';
import { archiveError, parseCheckId, readCheck, readReport, repositoryUrlError } from './check.models';

describe('Адрес репозитория', () => {
  it('принимает HTTPS-ссылки на GitHub и вложенные группы GitLab', () => {
    for (const url of [repo, '  https://www.github.com/org/my-project.git/ ', 'https://gitlab.com/a/b/c_d']) {
      expect(repositoryUrlError(url)).withContext(url).toBeNull();
    }
  });

  it('отклоняет посторонние хосты, параметры и ссылки на страницы внутри проекта', () => {
    for (const url of [
      ' ', 'git@github.com:org/repo.git', 'http://github.com/a/b', 'https://github.com.example.org/a/b',
      'https://user@github.com/a/b', 'https://github.com:8080/a/b', repo + '?ref=main', repo + '#readme',
      'https://github.com/owner', repo + '/tree/main', 'https://gitlab.com/a/b/-/issues',
      'https://github.com/a/.git', 'https://gitlab.com/a/b%20c',
    ]) {
      expect(repositoryUrlError(url)).withContext(url).toBeTruthy();
    }
  });
});

describe('Архив', () => {
  it('разрешает ZIP ровно в 50 МиБ и отклоняет превышение на один байт', () => {
    const file = new File([], 'project.ZIP');
    const size = spyOnProperty(file, 'size', 'get');
    size.and.returnValue(50 * 1024 * 1024);
    expect(archiveError(file)).toBeNull();
    size.and.returnValue(50 * 1024 * 1024 + 1);
    expect(archiveError(file)).toContain('50 МиБ');
  });
});

describe('Номер проверки в маршруте', () => {
  it('принимает только положительные целые числа без потери точности', () => {
    expect(parseCheckId('1')).toBe(1);
    expect(parseCheckId('9007199254740991')).toBe(Number.MAX_SAFE_INTEGER);
    for (const id of [null, '', '0', '01', '-1', '1.5', ' 2', '1e3', '9007199254740992']) {
      expect(parseCheckId(id)).withContext(String(id)).toBeNull();
    }
  });
});

describe('Ответы API', () => {
  it('отклоняет некорректный номер, неизвестный статус и неполный источник проверки', () => {
    const valid = check(1);
    for (const patch of [{ id: 0 }, { id: '1' }, { status: 'READY' }, { sourceValue: null }, { sourceType: 'TXT' }]) {
      expect(() => readCheck({ ...valid, ...patch }))
        .withContext(JSON.stringify(patch)).toThrowError(/данные проверки/);
    }
  });

  it('принимает граничные баллы и замечания без привязки к файлу', () => {
    const data = report(1);
    data.overallScore = 100;
    data.criteria[0].score = 0;
    expect(readReport(data)).toEqual(data);
  });

  it('отклоняет неполные критерии, оценки агента без описания и нестроковые рекомендации', () => {
    for (const patch of [
      { customCriteria: [{ name: 'README', description: 'Описание проекта' }] },
      { customAssessments: [{ name: 'README' }] },
      { recommendations: ['Добавьте примеры', 123] },
    ]) {
      expect(() => readReport({ ...report(1), ...patch }))
        .withContext(JSON.stringify(patch)).toThrowError(/отчёт/);
    }
  });

  it('проверяет структуру отчёта, баллы, важность и номер строки каждого замечания', () => {
    const data = report(1);
    const item = data.criteria[0];
    const finding = item.findings[0];
    for (const patch of [
      { checkId: -1 }, { source: null }, { overallScore: 101 }, { overallScore: '90' },
      { criteria: null }, { criteria: [{ ...item, score: -1 }] },
      { criteria: [{ ...item, findings: [{ ...finding, severity: 'DEBUG' }] }] },
      { criteria: [{ ...item, findings: [finding, { ...finding, line: 0 }] }] },
    ]) {
      expect(() => readReport({ ...data, ...patch })).withContext(JSON.stringify(patch)).toThrowError(/отчёт/);
    }
  });
});
