import { createApp } from '../../../testing/app';
import { criterion, repo, report } from '../../../testing/check-data';

describe('Отчёт по прямой ссылке', () => {
  let app: ReturnType<typeof createApp>;

  beforeEach(() => {
    app = createApp();
  });

  afterEach(() => app.http.verify());

  it('получает сохранённый отчёт, суммирует замечания по критериям и фильтрует их', async () => {
    await app.open('/checks/42/report');
    expect(app.get('[role="status"]').textContent).toContain('Загрузка');
    const data = report(42);
    data.criteria.push({
      criterionId: 'tests', criterionName: 'Тесты', score: 0, summary: 'Нет тестов',
      findings: [{ severity: 'ERROR', message: 'Не найдена папка tests' }],
    });
    app.http.expectOne({ method: 'GET', url: '/api/checks/42/report' }).flush(data);
    await app.settle();
    expect(app.get('a.report-source').getAttribute('href')).toBe(repo);
    expect(app.get('.score-value').textContent).toBe('82.5');
    expect(app.button('Все замечания').textContent).toContain('3');
    expect(app.button('Ошибки').textContent).toContain('1');
    expect(app.get('.finding-location').textContent).toContain('README.md');
    expect(app.get('.finding-location').textContent).toContain('строка 12');

    app.click('Ошибки');
    expect(app.button('Ошибки').getAttribute('aria-pressed')).toBe('true');
    expect(app.root.querySelectorAll('.finding').length).toBe(1);
    expect(app.get('.finding').textContent).toContain('Не найдена папка tests');
    expect(app.get('.no-findings').textContent).toContain('Нет замечаний этого типа');
    app.click('Предупреждения');
    expect(app.get('.finding').textContent).toContain('Уточните версию');
    app.click('Все замечания');
    expect(app.root.querySelectorAll('.finding').length).toBe(3);
  });

  it('показывает имя архива и исходные критерии для ручной оценки при отсутствии ответа агента', async () => {
    await app.open('/checks/9/report');
    app.http.expectOne('/api/checks/9/report').flush({
      ...report(9), source: { type: 'ARCHIVE', value: 'project.zip' }, customCriteria: [criterion],
    });
    await app.settle();
    expect(app.get('p.report-source').textContent).toContain('project.zip');
    const section = app.get('.report-custom');
    expect(section.textContent).toContain('Требуют ручной оценки');
    expect(section.textContent).toContain(criterion.description);
    expect(section.textContent).toContain(criterion.scale);
    expect(app.root.querySelector('.report-recommendations')).toBeNull();
  });

  it('отменяет предыдущую загрузку при смене номера и не делает посторонний адрес ссылкой', async () => {
    await app.open('/checks/1/report');
    const first = app.http.expectOne('/api/checks/1/report');
    await app.open('/checks/2/report');
    expect(first.cancelled).toBeTrue();
    const other = 'https://example.org/org/project';
    app.http.expectOne('/api/checks/2/report').flush({ ...report(2, other), criteria: [] });
    await app.settle();
    expect(app.get('p.report-source').textContent).toContain(other);
    expect(app.root.querySelector('a.report-source')).toBeNull();
    expect(app.get('main').textContent).toContain('Нет результатов по критериям');
  });

  it('предлагает узнать статус, если отчёт ещё не готов', async () => {
    await app.open('/checks/8/report');
    app.http.expectOne('/api/checks/8/report').flush(null, { status: 409, statusText: 'Conflict' });
    await app.settle();
    expect(app.get('main').textContent).toContain('Отчёт пока недоступен');
    expect(app.get('main a').getAttribute('href')).toBe('/checks/8/wait');
  });
});
