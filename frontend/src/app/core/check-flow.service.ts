import { computed, inject, Injectable, signal } from '@angular/core';
import { Router } from '@angular/router';
import { HttpErrorResponse } from '@angular/common/http';
import { firstValueFrom } from 'rxjs';
import { CheckApiService, checkErrorMessage } from './check-api.service';
import {
  AnalysisReport,
  archiveError,
  CheckResponse,
  CheckSubmission,
  CustomCriterion,
  LlmConfig,
  llmConfigError,
  LlmProvider,
  repositoryUrlError,
  SourceType,
} from './check.models';

export interface BatchRow {
  id: number;
  url: string;
  status: 'В очереди' | 'Проверяется' | 'Готово' | 'Ошибка';
  score?: number;
  error?: string;
}

@Injectable({ providedIn: 'root' })
export class CheckFlowService {
  private readonly api = inject(CheckApiService);
  private readonly router = inject(Router);
  readonly phase = signal<'editing' | 'submitting' | 'running' | 'done' | 'failed' | 'unknown'>('editing');
  readonly busy = computed(() => ['submitting', 'running'].includes(this.phase()));
  readonly check = signal<CheckResponse | null>(null);
  readonly reports = signal<Record<number, AnalysisReport>>({});
  readonly error = signal('');

  // Сохраняются только в памяти сессии на время переходов по страницам.
  sourceType: SourceType | 'LIST' = 'GIT_URL';
  url = '';
  file: File | null = null;
  criteria = signal<CustomCriterion[]>([]);
  llmProvider: LlmProvider = 'OPENROUTER';
  llmApiKey = '';

  readonly batchRows = signal<BatchRow[]>([]);
  readonly batchBusy = signal(false);

  buildLlmConfig(
      provider: LlmProvider = this.llmProvider,
      apiKey: string = this.llmApiKey,
  ): LlmConfig | undefined {
    const key = apiKey.trim();
    if (provider === 'OPENROUTER' && !key) {
      return undefined;
    }
    return {
      provider,
      ...(key ? { apiKey: key } : {}),
    };
  }

  async submitBatch(file: File): Promise<void> {
    if (this.batchBusy()) return;
    const llmValidation = llmConfigError(this.llmProvider, this.llmApiKey);
    if (llmValidation) {
      this.error.set(llmValidation);
      return;
    }

    this.batchBusy.set(true);
    this.batchRows.set([]);
    this.error.set('');

    try {
      const llmConfig = this.buildLlmConfig();
      const checks = await firstValueFrom(this.api.createBatch(file, this.criteria(), llmConfig));

      this.batchRows.set(checks.map(c => ({
        id: c.id,
        url: c.sourceValue,
        status: 'В очереди',
      })));

      checks.forEach(check => this.pollStatus(check.id));
    } catch (error) {
      this.error.set(checkErrorMessage(error));
    } finally {
      this.batchBusy.set(false);
    }
  }

  private pollStatus(id: number): void {
    const updateRow = (patch: Partial<BatchRow>) =>
        this.batchRows.update(rows => rows.map(r => r.id === id ? { ...r, ...patch } : r));

    const interval = setInterval(async () => {
      try {
        const check = await firstValueFrom(this.api.status(id));

        if (check.status === 'RUNNING') {
          updateRow({ status: 'Проверяется' });
        } else if (check.status === 'DONE') {
          clearInterval(interval);
          updateRow({ status: 'Готово' });
          const report = await firstValueFrom(this.api.report(id));
          updateRow({ score: report.overallScore });
        } else if (check.status === 'FAILED') {
          clearInterval(interval);
          updateRow({ status: 'Ошибка', error: 'Анализ не удался' });
        }
      } catch (e) {
        clearInterval(interval);
        updateRow({ status: 'Ошибка', error: checkErrorMessage(e) });
      }
    }, 2000);
  }

  async submit(input: CheckSubmission): Promise<void> {
    if (this.busy()) return;
    this.error.set('');
    const validation = input.type === 'GIT_URL'
        ? repositoryUrlError(input.url)
        : input.file ? archiveError(input.file) : 'Выберите архив проекта.';
    if (validation) {
      this.error.set(validation);
      return;
    }

    const effectiveProvider = input.llmConfig?.provider ?? this.llmProvider;
    const effectiveKey = input.llmConfig?.apiKey ?? this.llmApiKey;
    const llmValidation = llmConfigError(effectiveProvider, effectiveKey);
    if (llmValidation) {
      this.error.set(llmValidation);
      return;
    }

    const llmConfig = input.llmConfig ?? this.buildLlmConfig();
    const submission: CheckSubmission = { ...input, llmConfig };

    this.phase.set('submitting');
    this.check.set(null);
    try {
      const check = await firstValueFrom(this.api.create(submission));
      this.check.set(check);
      if (check.status !== 'PENDING') throw new Error('Не удалось запустить проверку. Попробуйте ещё раз.');
      this.phase.set('running');
      await this.router.navigate(['/checks', check.id, 'wait']);
      const report = await firstValueFrom(this.api.run(check.id, llmConfig));
      this.reports.update(reports => ({ ...reports, [report.checkId]: report }));
      this.check.set({ ...check, status: 'DONE' });
      this.phase.set('done');
    } catch (error) {
      const uncertain = !!this.check() && error instanceof HttpErrorResponse
          && [0, 502, 503, 504].includes(error.status);
      this.phase.set(uncertain ? 'unknown' : 'failed');
      this.error.set(checkErrorMessage(error));
      if (this.check() && !uncertain) this.check.update(check => check && { ...check, status: 'FAILED' });
    }
  }
}