import { HttpErrorResponse, provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { fakeAsync, TestBed, tick } from '@angular/core/testing';
import { firstValueFrom, TimeoutError } from 'rxjs';
import { check, criterion, repo, report } from '../../testing/check-data';
import { CheckApiService, checkErrorMessage } from './check-api.service';

describe('CheckApiService', () => {
  let api: CheckApiService;
  let http: HttpTestingController;

  beforeEach(() => {
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting()] });
    api = TestBed.inject(CheckApiService);
    http = TestBed.inject(HttpTestingController);
  });

  afterEach(() => http.verify());

  it('нормализует ссылку и опускает пустой список критериев', async () => {
    const created = firstValueFrom(api.create({
      type: 'GIT_URL', url: ' ' + repo + '/ ', file: null, customCriteria: [],
    }));
    const request = http.expectOne({ method: 'POST', url: '/api/checks' });
    expect(request.request.body).toEqual({ type: 'GIT_URL', value: repo });
    request.flush(check(5));
    expect(await created).toEqual(check(5));
  });

  it('передаёт повреждённый ZIP без критериев и возвращает ошибку 415', async () => {
    const file = new File(['data'], 'project.zip');
    const created = firstValueFrom(api.create({ type: 'ARCHIVE', file, url: '', customCriteria: [] }));
    const request = http.expectOne({ method: 'POST', url: '/api/checks/archive' });
    const body: FormData = request.request.body;
    expect(body.getAll('file')).toEqual([file]);
    expect(body.has('customCriteria')).toBeFalse();
    request.flush(null, { status: 415, statusText: 'Unsupported Media Type' });
    await expectAsync(created).toBeRejectedWith(jasmine.objectContaining({ status: 415 }));
  });

  it('передаёт список и критерии одним запросом и читает все созданные задачи', async () => {
    const second = 'https://gitlab.com/group/second';
    const file = new File([repo + '\n' + second], 'repos.txt', { type: 'text/plain' });
    const created = firstValueFrom(api.createBatch(file, [criterion]));
    const request = http.expectOne({ method: 'POST', url: '/api/checks/archive' });
    const body: FormData = request.request.body;
    expect(body.get('file')).toBe(file);
    const part = body.get('customCriteria') as Blob;
    expect(part.type).toBe('application/json');
    expect(JSON.parse(await part.text())).toEqual([criterion]);
    const response = [check(1), check(2, second)];
    request.flush(response, { status: 201, statusText: 'Created' });
    expect(await created).toEqual(response);
  });

  it('отклоняет ответ целиком, если среди созданных задач есть некорректная', async () => {
    const file = new File([repo + '\n' + repo + '-two'], 'repos.txt');
    const created = firstValueFrom(api.createBatch(file, []));
    const request = http.expectOne({ method: 'POST', url: '/api/checks/archive' });
    request.flush([check(1), { ...check(2, repo + '-two'), id: null }], { status: 201, statusText: 'Created' });
    await expectAsync(created).toBeRejectedWithError(/данные проверки/);
  });

  it('не принимает статус или результат запуска другой проверки', async () => {
    const status = firstValueFrom(api.status(5));
    http.expectOne({ method: 'GET', url: '/api/checks/5' }).flush(check(6));
    await expectAsync(status).toBeRejectedWithError(/данные этой проверки/);

    const result = firstValueFrom(api.run(5));
    http.expectOne({ method: 'POST', url: '/api/checks/5/run' }).flush(report(6));
    await expectAsync(result).toBeRejectedWithError(/нужный отчёт/);
  });

  it('прерывает зависший запрос статуса через 15 секунд', fakeAsync(() => {
    const onError = jasmine.createSpy();
    api.status(5).subscribe({ error: onError });
    const request = http.expectOne('/api/checks/5');
    tick(14_999);
    expect(onError).not.toHaveBeenCalled();
    tick(1);
    expect(request.cancelled).toBeTrue();
    expect(onError).toHaveBeenCalledWith(jasmine.any(TimeoutError));
    expect(checkErrorMessage(onError.calls.first().args[0])).toContain('долго не отвечает');
  }));
});

describe('Сообщения об ошибках', () => {
  it('отличает недоступность сервера от отсутствующей проверки и некорректного запроса', () => {
    for (const status of [0, 502, 503]) {
      expect(checkErrorMessage(new HttpErrorResponse({ status }))).toContain('подключиться');
    }
    expect(checkErrorMessage(new HttpErrorResponse({ status: 404 }))).toContain('не найдена');
    expect(checkErrorMessage(new HttpErrorResponse({ status: 400 }))).toContain('Проверьте данные');
  });
});
