import { createApp } from '../../../testing/app';
import { check } from '../../../testing/check-data';

describe('Переход по ссылке на проверку', () => {
  let app: ReturnType<typeof createApp>;

  beforeEach(() => {
    app = createApp();
  });

  afterEach(() => app.http.verify());

  it('игнорирует запоздалый ответ о предыдущей проверке', async () => {
    await app.open('/checks/1/wait');
    const first = app.http.expectOne('/api/checks/1');
    await app.open('/checks/2/wait');
    app.http.expectOne('/api/checks/2').flush({ ...check(2), status: 'FAILED' });
    first.flush({ ...check(1), status: 'DONE' });
    await app.settle();
    expect(app.get('h1').textContent).toContain('Не удалось проверить проект');
    expect(app.root.querySelector('a[href="/checks/1/report"]')).toBeNull();
  });

  it('даёт повторить запрос статуса после сетевой ошибки', async () => {
    await app.open('/checks/3/wait');
    app.http.expectOne('/api/checks/3').error(new ProgressEvent('error'));
    await app.settle();
    expect(app.get('main').textContent).toContain('Не удалось подключиться');
    app.click('Обновить статус');
    app.http.expectOne('/api/checks/3').flush(check(3));
    await app.settle();
    expect(app.get('h1').textContent).toContain('ещё не началась');
  });

  it('отклоняет неверный номер и показывает 404 для неизвестного маршрута без запросов к API', async () => {
    for (const path of ['/checks/0/wait', '/checks/bad/report']) {
      await app.open(path);
      expect(app.get('h1').textContent).toContain('Неверный номер проверки');
    }
    await app.open('/missing');
    expect(app.get('h1').textContent).toContain('Страница не найдена');
    expect(app.get('main a').getAttribute('href')).toBe('/');
  });
});
