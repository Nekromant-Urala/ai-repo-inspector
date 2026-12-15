import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { provideRouter, Router } from '@angular/router';
import { AppComponent } from '../app/app.component';
import { routes } from '../app/app.routes';

export function createApp() {
  TestBed.configureTestingModule({
    imports: [AppComponent],
    providers: [provideRouter(routes), provideHttpClient(), provideHttpClientTesting()],
  });
  const fixture = TestBed.createComponent(AppComponent);
  const router = TestBed.inject(Router);
  const http = TestBed.inject(HttpTestingController);
  const root: HTMLElement = fixture.nativeElement;
  fixture.autoDetectChanges();

  async function open(path: string) {
    await router.navigateByUrl(path);
    fixture.detectChanges();
  }

  async function settle() {
    // Дать продолжению firstValueFrom изменить сигналы до ожидания навигации.
    await Promise.resolve();
    fixture.detectChanges();
    await fixture.whenStable();
  }

  function get<T extends HTMLElement = HTMLElement>(selector: string): T {
    const element = root.querySelector<T>(selector);
    if (!element) throw new Error('Элемент не найден: ' + selector);
    return element;
  }

  function button(label: string): HTMLButtonElement {
    const match = Array.from(root.querySelectorAll('button')).find(b =>
      b.getAttribute('aria-label') === label || b.textContent?.includes(label));
    if (!match) throw new Error('Кнопка не найдена: ' + label);
    return match;
  }

  function click(label: string) {
    button(label).click();
    fixture.detectChanges();
  }

  function fill(selector: string, value: string) {
    const input = get<HTMLInputElement | HTMLTextAreaElement>(selector);
    input.value = value;
    input.dispatchEvent(new Event('input'));
  }

  function upload(selector: string, file: File) {
    const input = get<HTMLInputElement>(selector);
    const files = new DataTransfer();
    files.items.add(file);
    input.files = files.files;
    input.dispatchEvent(new Event('change'));
    fixture.detectChanges();
  }

  return { fixture, router, http, root, open, settle, get, button, click, fill, upload };
}
