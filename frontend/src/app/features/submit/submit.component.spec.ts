import { fakeAsync, flushMicrotasks, TestBed, tick } from '@angular/core/testing';
import { createApp } from '../../../testing/app';
import { check, criterion, repo, report } from '../../../testing/check-data';
import { CheckFlowService } from '../../core/check-flow.service';

describe('Форма проверки', () => {
  let app: ReturnType<typeof createApp>;

  beforeEach(async () => {
    app = createApp();
    await app.open('/');
  });

  afterEach(() => app.http.verify());

  it('показывает ошибку ссылки после отправки и не создаёт проверку', () => {
    expect(app.get('#url-error').textContent).toBe('');
    app.fill('#repository-url', repo + '/issues');
    app.click('Начать проверку');
    expect(app.get('#repository-url').getAttribute('aria-invalid')).toBe('true');
    expect(app.get('#url-error').textContent).toContain('ссылку на репозиторий');
  });

  describe('Архив', () => {
    beforeEach(() => app.click('Архив проекта'));

    it('блокирует отправку без файла, с пустым ZIP или неверным расширением', () => {
      app.click('Начать проверку');
      expect(app.get('#archive-error').textContent).toContain('Выберите архив');
      app.upload('#project-archive', new File([], 'empty.zip'));
      app.click('Начать проверку');
      expect(app.get('#archive-error').textContent).toContain('Файл пуст');
      app.upload('#project-archive', new File(['abc'], 'code.7z'));
      app.click('Начать проверку');
      expect(app.get('#archive-error').textContent).toContain('ZIP');
    });

    it('принимает один файл перетаскиванием, позволяет заменить и удалить его', () => {
      const transfer = new DataTransfer();
      transfer.items.add(new File(['a'], 'first.zip'));
      const zone = app.get('.drop-zone');
      zone.dispatchEvent(new DragEvent('drop', { dataTransfer: transfer }));
      app.fixture.detectChanges();
      expect(app.get('.selected-file').textContent).toContain('first.zip');
      expect(app.get('.selected-file').textContent).toContain('1 КиБ');

      transfer.items.add(new File(['b'], 'second.zip'));
      zone.dispatchEvent(new DragEvent('drop', { dataTransfer: transfer }));
      app.click('Начать проверку');
      expect(app.get('#archive-error').textContent).toContain('один архив');

      app.upload('#project-archive', new File(['c'], 'new.zip'));
      expect(app.get('#archive-error').textContent).toBe('');
      expect(app.get('.selected-file').textContent).toContain('new.zip');
      app.click('Убрать архив');
      expect(app.root.querySelector('.selected-file')).toBeNull();
    });

    it('сохраняет файл и критерии после ошибок 413 и 415 для повторной отправки', async () => {
      const file = new File(['abc'], 'code.zip');
      app.upload('#project-archive', file);
      addCriterion(criterion.name);
      for (const [status, message] of [[413, 'слишком большой'], [415, 'не поддерживается']] as const) {
        app.click('Начать проверку');
        const request = app.http.expectOne('/api/checks/archive');
        expect(request.request.body.get('file')).toBe(file);
        expect(request.request.body.has('customCriteria')).toBeTrue();
        request.flush(null, { status, statusText: 'Upload error' });
        await app.settle();
        expect(app.get('[role="alert"]').textContent).toContain(message);
        expect(app.get('.selected-file').textContent).toContain(file.name);
        expect(app.button('Начать проверку').disabled).toBeFalse();
      }
    });
  });

  function addCriterion(name: string) {
    app.click('Добавить');
    app.fill('#criterion-name', name);
    app.fill('#criterion-scale', ' ' + criterion.scale + ' ');
    app.fill('#criterion-description', ' ' + criterion.description + ' ');
    app.click('Сохранить критерий');
  }

  it('не сохраняет пробелы и слишком длинные поля, отмена возвращает фокус', () => {
    addCriterion('   ');
    expect(app.get('#criterion-name').getAttribute('aria-invalid')).toBe('true');
    app.fill('#criterion-name', 'a'.repeat(121));
    app.fill('#criterion-scale', 'b'.repeat(161));
    app.fill('#criterion-description', 'c'.repeat(2001));
    app.click('Сохранить критерий');
    expect(app.root.querySelectorAll('dialog [aria-invalid="true"]').length).toBe(3);
    app.click('Отмена');
    expect(app.root.querySelector('dialog')).toBeNull();
    expect(app.root.querySelector('.custom-criterion')).toBeNull();
    expect(document.activeElement).toBe(app.button('Добавить'));
  });

  it('клик за пределами диалога отменяет правки, а клик внутри оставляет его открытым', () => {
    addCriterion(criterion.name);
    app.click('Изменить критерий ' + criterion.name);
    app.fill('#criterion-name', 'Черновик');
    const dialog = app.get<HTMLDialogElement>('dialog');
    const bounds = dialog.getBoundingClientRect();
    const clientY = Math.round(bounds.top + bounds.height / 2);
    dialog.dispatchEvent(new MouseEvent('click', { clientX: Math.round(bounds.left + bounds.width / 2), clientY }));
    expect(dialog.open).toBeTrue();

    dialog.dispatchEvent(new MouseEvent('click', { clientX: Math.floor(bounds.left) - 1, clientY }));
    app.fixture.detectChanges();
    expect(app.root.querySelector('dialog')).toBeNull();
    expect(app.get('.custom-criterion strong').textContent).toBe(criterion.name);
  });

  it('отправляет только сохранённый критерий после редактирования и удаления', async () => {
    addCriterion('Первый');
    addCriterion('Второй');
    app.click('Изменить критерий Первый');
    expect(app.get<HTMLInputElement>('#criterion-name').value).toBe('Первый');
    app.fill('#criterion-name', ' ' + criterion.name + ' ');
    app.click('Сохранить критерий');
    app.click('Удалить критерий Второй');

    app.fill('#repository-url', repo);
    app.click('Начать проверку');
    const create = app.http.expectOne('/api/checks');
    expect(create.request.body).toEqual({ type: 'GIT_URL', value: repo, customCriteria: [criterion] });
    create.flush(null, { status: 400, statusText: 'Bad Request' });
    await app.settle();
    expect(app.get('.custom-criterion').textContent).toContain(criterion.name);
  });

  describe('Список репозиториев', () => {
    beforeEach(() => app.click('Список ссылок'));

    it('не отправляет предыдущий список после очистки выбора файла', () => {
      app.upload('#repo-list', new File([repo], 'repos.txt'));
      const input = app.get<HTMLInputElement>('#repo-list');
      input.value = '';
      input.dispatchEvent(new Event('change'));
      app.get<HTMLFormElement>('form').requestSubmit();
      app.fixture.detectChanges();
      expect(app.button('Проверить список').disabled).toBeTrue();
      expect(app.get('[role="status"]').textContent).toContain('Выберите файл со списком ссылок');
    });

    it('принимает TXT и ZIP до 50 МиБ и сбрасывает выбор при ошибке', () => {
      expect(app.button('Проверить список').disabled).toBeTrue();
      const zip = new File(['data'], 'repos.ZIP');
      spyOnProperty(zip, 'size', 'get').and.returnValue(50 * 1024 * 1024);
      app.upload('#repo-list', zip);
      expect(app.get('[role="status"]').textContent).toContain(zip.name);
      expect(app.button('Проверить список').disabled).toBeFalse();

      app.upload('#repo-list', new File([repo], 'repos.csv'));
      expect(app.get('[role="status"]').textContent).toContain('TXT или ZIP');
      expect(app.button('Проверить список').disabled).toBeTrue();

      const file = new File([repo], 'repos.TXT');
      const size = spyOnProperty(file, 'size', 'get').and.returnValue(50 * 1024 * 1024);
      app.upload('#repo-list', file);
      expect(app.button('Проверить список').disabled).toBeFalse();
      size.and.returnValue(50 * 1024 * 1024 + 1);
      app.upload('#repo-list', file);
      expect(app.get('[role="status"]').textContent).toContain('слишком большой');
      expect(app.button('Проверить список').disabled).toBeTrue();
    });

    it('блокирует форму на время загрузки списка и разрешает повторить запрос после отказа', async () => {
      app.upload('#repo-list', new File(['bad url'], 'repos.txt'));
      addCriterion(criterion.name);
      app.click('Проверить список');
      expect(app.button('Проверить список').disabled).toBeTrue();
      expect(app.get<HTMLInputElement>('#repo-list').disabled).toBeTrue();
      const upload = app.http.expectOne({ method: 'POST', url: '/api/checks/archive' });
      const part = upload.request.body.get('customCriteria') as Blob;
      expect(JSON.parse(await part.text())).toEqual([criterion]);
      upload.flush(null, { status: 400, statusText: 'Bad Request' });
      await app.settle();
      expect(app.get('[role="alert"]').textContent).toContain('Проверьте данные');
      expect(app.button('Проверить список').disabled).toBeFalse();
      expect(app.root.querySelector('tbody')).toBeNull();
    });

    it('показывает результаты опроса и ссылку только для успешной проверки', fakeAsync(() => {
      const second = 'https://gitlab.com/group/other';
      const file = new File([repo + '\n' + second], 'repos.txt');
      app.upload('#repo-list', file);
      app.click('Проверить список');
      const upload = app.http.expectOne({ method: 'POST', url: '/api/checks/archive' });
      expect(upload.request.body.get('file')).toBe(file);
      upload.flush([check(10), check(11, second)]);
      flushMicrotasks();
      app.fixture.detectChanges();
      const rows = app.get<HTMLTableSectionElement>('tbody').rows;
      expect(rows.length).toBe(2);
      expect(rows[0].textContent).toContain('В очереди');

      tick(2_000);
      app.http.expectOne('/api/checks/11').flush({ ...check(11, second), status: 'FAILED' });
      app.http.expectOne('/api/checks/10').flush({ ...check(10), status: 'DONE' });
      flushMicrotasks();
      app.http.expectOne('/api/checks/10/report').flush(report(10));
      flushMicrotasks();
      app.fixture.detectChanges();
      expect(rows[0].textContent).toContain('82.5');
      expect(rows[0].querySelector('a')?.getAttribute('href')).toBe('/checks/10/report');
      expect(rows[1].textContent).toContain('Анализ не удался');
      expect(rows[1].querySelector('a')).toBeNull();
    }));

    it('сохраняет таблицу при возврате из отчёта', async () => {
      TestBed.inject(CheckFlowService).batchRows.set([
        { id: 10, url: repo, status: 'Готово', score: 82.5 },
        { id: 11, url: repo + '2', status: 'Ошибка', error: 'Анализ не удался' },
      ]);
      app.fixture.detectChanges();
      app.get('tbody a[href="/checks/10/report"]').click();
      await app.settle();
      app.http.expectOne({ method: 'GET', url: '/api/checks/10/report' }).flush(report(10));
      await app.settle();
      expect(app.get('h1').textContent).toContain('Результаты проверки');
      app.get('main a[href="/"]').click();
      await app.settle();
      expect(app.root.querySelectorAll('tbody tr').length).toBe(2);
      expect(app.get('tbody').textContent).toContain('82.5');
      expect(app.get('tbody').textContent).toContain('Ошибка');
    });
  });
});
