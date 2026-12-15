import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { fakeAsync, flushMicrotasks, TestBed, tick } from '@angular/core/testing';
import { provideRouter, Router } from '@angular/router';
import { check, repo, report } from '../../testing/check-data';
import { CheckFlowService } from './check-flow.service';
import { CheckSubmission } from './check.models';

describe('CheckFlowService', () => {
  const input: CheckSubmission = { type: 'GIT_URL', url: repo, file: null, customCriteria: [] };
  let flow: CheckFlowService;
  let http: HttpTestingController;

  beforeEach(() => {
    TestBed.configureTestingModule({ providers: [provideRouter([]), provideHttpClient(), provideHttpClientTesting()] });
    flow = TestBed.inject(CheckFlowService);
    http = TestBed.inject(HttpTestingController);
  });

  afterEach(() => http.verify());

  it('отклоняет некорректные данные до создания проверки', async () => {
    await flow.submit({ ...input, url: ' ' });
    expect(flow.error()).toContain('Вставьте ссылку');
    await flow.submit({ ...input, type: 'ARCHIVE' });
    expect(flow.error()).toContain('Выберите архив');
    await flow.submit({ ...input, type: 'ARCHIVE', file: new File([], 'empty.zip') });
    expect(flow.error()).toContain('пуст');
    expect(flow.busy()).toBeFalse();
  });

  it('не запускает повторно проверку, уже начатую на сервере', async () => {
    const submitted = flow.submit(input);
    http.expectOne('/api/checks').flush({ ...check(3), status: 'RUNNING' });
    await submitted;
    expect(flow.phase()).toBe('failed');
    expect(flow.error()).toContain('Не удалось запустить');
  });

  it('защищает от повторной отправки и снимает блокировку после ошибки анализа', fakeAsync(() => {
    spyOn(TestBed.inject(Router), 'navigate').and.resolveTo(true);
    void flow.submit(input);
    void flow.submit(input);
    http.expectOne('/api/checks').flush(check(3));
    flushMicrotasks();

    expect(flow.phase()).toBe('running');
    void flow.submit(input);
    http.expectOne('/api/checks/3/run').flush(null, { status: 500, statusText: 'Error' });
    flushMicrotasks();
    expect(flow.busy()).toBeFalse();
    expect(flow.phase()).toBe('failed');
    expect(flow.check()?.status).toBe('FAILED');
    expect(flow.error()).toContain('Не удалось выполнить проверку');
  }));

  it('после удаления дублей на сервере ожидает одну задачу и не запускает её повторно', fakeAsync(() => {
    const file = new File(['# repos\r\n  ' + repo + '  \r\n\r\n' + repo], 'repos.txt');
    void flow.submitBatch(file);
    const upload = http.expectOne({ method: 'POST', url: '/api/checks/archive' });
    expect(upload.request.body.has('customCriteria')).toBeFalse();
    upload.flush([check(7)], { status: 201, statusText: 'Created' });
    flushMicrotasks();

    tick(2_000);
    http.expectOne({ method: 'GET', url: '/api/checks/7' }).flush(check(7));
    flushMicrotasks();
    expect(flow.batchRows()).toEqual([{ id: 7, url: repo, status: 'В очереди' }]);
    http.expectNone('/api/checks/7/report');

    tick(2_000);
    http.expectOne({ method: 'GET', url: '/api/checks/7' }).flush({ ...check(7), status: 'DONE' });
    flushMicrotasks();
    http.expectOne({ method: 'GET', url: '/api/checks/7/report' }).flush(report(7));
    flushMicrotasks();
    http.expectNone('/api/checks/7/run');
    expect(flow.batchRows()).toEqual([{ id: 7, url: repo, status: 'Готово', score: 82.5 }]);
  }));

  it('опрашивает задачи независимо и прекращает запросы после завершения или ошибки', fakeAsync(() => {
    const file = new File([[repo, repo + '2', repo + '3'].join('\n')], 'repos.txt');
    void flow.submitBatch(file);
    void flow.submitBatch(file);
    expect(flow.batchBusy()).toBeTrue();
    const upload = http.expectOne({ method: 'POST', url: '/api/checks/archive' });
    expect(upload.request.body.get('file')).toBe(file);
    upload.flush([check(1), check(2, repo + '2'), check(3, repo + '3')]);
    flushMicrotasks();
    expect(flow.batchBusy()).toBeFalse();
    expect(flow.batchRows().map(r => r.status)).toEqual(['В очереди', 'В очереди', 'В очереди']);

    tick(2_000);
    http.expectOne('/api/checks/2').flush({ ...check(2, repo + '2'), status: 'FAILED' });
    http.expectOne('/api/checks/3').flush(null, { status: 503, statusText: 'Unavailable' });
    http.expectOne('/api/checks/1').flush({ ...check(1), status: 'RUNNING' });
    flushMicrotasks();
    expect(flow.batchRows()[0].status).toBe('Проверяется');

    tick(2_000);
    http.expectOne('/api/checks/1').flush({ ...check(1), status: 'DONE' });
    flushMicrotasks();
    http.expectOne({ method: 'GET', url: '/api/checks/1/report' }).flush({ ...report(1), overallScore: 0 });
    tick(2_000);
    expect(flow.batchRows()).toEqual([
      { id: 1, url: repo, status: 'Готово', score: 0 },
      { id: 2, url: repo + '2', status: 'Ошибка', error: 'Анализ не удался' },
      { id: 3, url: repo + '3', status: 'Ошибка', error: jasmine.stringMatching(/подключиться/) },
    ]);
    http.expectNone(() => true, 'повторный опрос завершённых задач');
  }));

  it('отображает ошибку, если сервер не вернул отчёт по готовой задаче', fakeAsync(() => {
    void flow.submitBatch(new File([repo], 'repos.txt'));
    http.expectOne('/api/checks/archive').flush([check(4)]);
    flushMicrotasks();
    tick(2_000);
    http.expectOne('/api/checks/4').flush({ ...check(4), status: 'DONE' });
    flushMicrotasks();
    http.expectOne('/api/checks/4/report').flush(null, { status: 404, statusText: 'Not Found' });
    flushMicrotasks();
    expect(flow.batchRows()[0].status).toBe('Ошибка');
    expect(flow.batchRows()[0].error).toContain('не найдена');
    expect(flow.batchRows()[0].score).toBeUndefined();
  }));
});
