import { TestRequest } from '@angular/common/http/testing';
import { createApp } from '../testing/app';
import { check, criterion, repo, report } from '../testing/check-data';
import { AnalysisReport } from './core/check.models';

describe('Проверка проекта', () => {
  let app: ReturnType<typeof createApp>;

  beforeEach(async () => {
    app = createApp();
    await app.open('/');
  });

  afterEach(() => app.http.verify());

  async function startCheck() {
    app.fill('#repository-url', repo);
    app.click('Начать проверку');
    app.http.expectOne({ method: 'POST', url: '/api/checks' }).flush(check(7));
    await app.settle();
    return app.http.expectOne({ method: 'POST', url: '/api/checks/7/run' });
  }

  async function finishCheck(run: TestRequest, result: AnalysisReport) {
    run.flush(result);
    await Promise.resolve();
    app.fixture.detectChanges();
    // Пока открывается отчёт, экран ожидания может успеть запросить статус.
    const status = app.http.match({ method: 'GET', url: '/api/checks/' + result.checkId });
    expect(status.length).toBeLessThanOrEqual(1);
    status[0]?.flush({
      id: result.checkId, status: 'DONE', sourceType: result.source.type, sourceValue: result.source.value,
    });
    await app.fixture.whenStable();
  }

  it('переходит от формы к ожиданию и открывает результат запуска без повторного запроса отчёта', async () => {
    const run = await startCheck();
    expect(app.router.url).toBe('/checks/7/wait');
    expect(app.get('main h1').textContent).toContain('Проверяем проект');
    expect(app.get('nav .active').textContent).toContain('Проверка');

    await finishCheck(run, report(7));
    expect(app.router.url).toBe('/checks/7/report');
    expect(app.get('nav .active').textContent).toContain('Отчёт');
    expect(app.get('[role="meter"]').getAttribute('aria-valuenow')).toBe('82.5');
    expect(app.get('a.report-source').getAttribute('href')).toBe(repo);
  });

  it('не уводит пользователя с формы, если он ушёл со страницы ожидания', async () => {
    const run = await startCheck();
    app.get('nav a').click();
    await app.settle();
    expect(app.get<HTMLInputElement>('#repository-url').value).toBe(repo);
    expect(app.get('a[href="/checks/7/wait"]').textContent).toContain('Вернуться');

    run.flush(report(7));
    await app.settle();
    expect(app.router.url).toBe('/');
    expect(app.button('Начать проверку').disabled).toBeFalse();
  });

  it('после таймаута позволяет узнать статус и открыть готовый отчёт без повторного запуска', async () => {
    const run = await startCheck();
    run.flush(null, { status: 504, statusText: 'Gateway Timeout' });
    await app.settle();
    expect(app.get('h1').textContent).toContain('Не удалось получить ответ');
    expect(app.get('[role="alert"]').textContent).toContain('Проверка могла продолжиться');

    app.click('Уточнить статус');
    app.http.expectOne({ method: 'GET', url: '/api/checks/7' }).flush({ ...check(7), status: 'RUNNING' });
    await app.settle();
    expect(app.get('app-check-status h1').textContent).toContain('ещё идёт');
    app.click('Обновить статус');
    expect(app.button('Обновить статус').disabled).toBeTrue();
    app.http.expectOne('/api/checks/7').flush({ ...check(7), status: 'DONE' });
    await app.settle();
    expect(app.get('a[href="/checks/7/report"]').textContent).toContain('Открыть отчёт');
  });

  it('показывает оценку критерия и рекомендации агента в отчёте', async () => {
    app.click('Добавить');
    app.fill('#criterion-name', criterion.name);
    app.fill('#criterion-scale', criterion.scale);
    app.fill('#criterion-description', criterion.description);
    app.click('Сохранить критерий');

    const run = await startCheck();
    const assessment = { name: criterion.name, description: 'В README описан запуск проекта.' };
    const recommendations = ['Добавьте пример запроса', 'Укажите версию Node.js'];
    await finishCheck(run, {
      ...report(7), customCriteria: [criterion], customAssessments: [assessment], recommendations,
    });

    expect(app.get('.custom-name').textContent).toBe(criterion.name);
    expect(app.get('.custom-description').textContent).toBe(assessment.description);
    expect(app.root.querySelector('#custom-criteria-heading')).toBeNull();
    const items = app.root.querySelectorAll('.recommendation-list li');
    expect(Array.from(items, item => item.textContent)).toEqual(recommendations);
  });
});
