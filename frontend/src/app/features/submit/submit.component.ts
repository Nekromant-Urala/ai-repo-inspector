import { Component, ElementRef, inject, ViewChild } from '@angular/core';
import { FormControl, ReactiveFormsModule } from '@angular/forms';
import { RouterLink } from '@angular/router';
import { CheckFlowService } from '../../core/check-flow.service';
import {
  archiveError,
  CustomCriterion,
  LLM_PROVIDERS,
  llmConfigError,
  LlmProvider,
  repositoryUrlError,
  SourceType,
} from '../../core/check.models';
import { CriterionDialogComponent } from '../custom-criteria/criterion-dialog.component';

@Component({
  selector: 'app-submit',
  standalone: true,
  imports: [ReactiveFormsModule, RouterLink, CriterionDialogComponent],
  templateUrl: './submit.component.html',
})
export class SubmitComponent {
  readonly flow = inject(CheckFlowService);
  readonly providers = LLM_PROVIDERS;
  readonly url = new FormControl(this.flow.url, {
    nonNullable: true,
    validators: [control => repositoryUrlError(control.value) ? { repositoryUrl: true } : null],
  });
  readonly llmProvider = new FormControl<LlmProvider>(this.flow.llmProvider, { nonNullable: true });
  readonly llmApiKey = new FormControl(this.flow.llmApiKey, { nonNullable: true });

  @ViewChild('fileInput') fileInput?: ElementRef<HTMLInputElement>;
  @ViewChild('addCriterionButton') addCriterionButton?: ElementRef<HTMLButtonElement>;
  submitted = false;
  fileError = '';
  dragging = false;
  dialogOpen = false;
  editingIndex: number | null = null;
  showApiKey = false;
  private dialogTrigger: HTMLElement | null = null;

  readonly modules = [
    { mark: 'Aa', name: 'README', description: 'Документация и инструкции' },
    { mark: '</>', name: 'Качество кода', description: 'Настройки линтера и пометки в коде' },
    { mark: '✓', name: 'Тестирование', description: 'Наличие тестов в проекте' },
    { mark: '▤', name: 'Структура', description: 'Организация файлов и папок' },
    { mark: '⑂', name: 'Git-история', description: 'История изменений' },
    { mark: '◇', name: 'Безопасность', description: 'Ключи и токены в коде' },
  ];

  selectedListFile: File | null = null;
  listMessage = '';

  get urlError(): string | null {
    return this.url.touched || this.submitted ? repositoryUrlError(this.url.value) : null;
  }

  get selectedProviderOption() {
    return this.providers.find(p => p.value === this.llmProvider.value) ?? this.providers[0];
  }

  get llmKeyError(): string | null {
    return this.llmApiKey.touched || this.submitted
        ? llmConfigError(this.llmProvider.value, this.llmApiKey.value)
        : null;
  }

  get editingCriterion(): CustomCriterion | null {
    return this.editingIndex === null ? null : this.flow.criteria()[this.editingIndex] ?? null;
  }

  onProviderChange(): void {
    this.flow.llmProvider = this.llmProvider.value;
    this.flow.error.set('');
  }

  onApiKeyInput(): void {
    this.flow.llmApiKey = this.llmApiKey.value;
    this.flow.error.set('');
  }

  readList(event: Event): void {
    const file = (event.target as HTMLInputElement).files?.[0];
    this.selectedListFile = null;
    this.listMessage = '';
    if (!file) return;

    if (file.size > 50 * 1024 * 1024) {
      this.listMessage = 'Файл слишком большой (макс. 50 МБ).';
      return;
    }
    const name = file.name.toLowerCase();
    if (!name.endsWith('.txt') && !name.endsWith('.zip')) {
      this.listMessage = 'Выберите файл TXT или ZIP.';
      return;
    }

    this.selectedListFile = file;
    this.listMessage = `Выбран файл: ${file.name}`;
  }

  setSource(type: SourceType | 'LIST'): void {
    if (this.flow.busy()) return;
    this.flow.sourceType = type;
    this.flow.error.set('');
    this.submitted = false;
  }

  rememberUrl(): void { this.flow.url = this.url.value; this.flow.error.set(''); }

  selectFile(event: Event): void {
    const input = event.target as HTMLInputElement;
    this.acceptFiles(input.files);
    input.value = '';
  }

  onDrop(event: DragEvent): void {
    event.preventDefault();
    this.dragging = false;
    if (!this.flow.busy()) this.acceptFiles(event.dataTransfer?.files ?? null);
  }

  acceptFiles(files: FileList | null): void {
    if (!files?.length) return;
    this.flow.error.set('');
    if (files.length !== 1) { this.fileError = 'Выберите один архив проекта.'; return; }
    const file = files[0];
    this.fileError = archiveError(file) ?? '';
    if (!this.fileError) this.flow.file = file;
  }

  removeFile(): void { this.flow.file = null; this.fileError = ''; this.flow.error.set(''); }

  fileSize(bytes: number): string {
    return bytes < 1024 * 1024 ? `${Math.ceil(bytes / 1024)} КиБ` : `${(bytes / 1024 / 1024).toFixed(1)} МиБ`;
  }

  openCriterion(event: Event, index: number | null = null): void {
    this.dialogTrigger = event.currentTarget as HTMLElement;
    this.editingIndex = index;
    this.dialogOpen = true;
  }

  saveCriterion(criterion: CustomCriterion): void {
    this.flow.criteria.update(criteria => this.editingIndex === null
        ? [...criteria, criterion]
        : criteria.map((item, index) => index === this.editingIndex ? criterion : item));
    this.closeDialog();
  }

  closeDialog(): void {
    this.dialogOpen = false;
    this.dialogTrigger?.focus();
  }

  removeCriterion(index: number): void {
    this.flow.criteria.update(criteria => criteria.filter((_, itemIndex) => index !== itemIndex));
    this.flow.error.set('');
    this.addCriterionButton?.nativeElement.focus();
  }

  submit(): void {
    if (this.flow.busy()) return;

    this.submitted = true;
    this.llmApiKey.markAsTouched();
    this.flow.llmProvider = this.llmProvider.value;
    this.flow.llmApiKey = this.llmApiKey.value;

    if (llmConfigError(this.llmProvider.value, this.llmApiKey.value)) {
      return;
    }

    if (this.flow.sourceType === 'LIST') {
      if (!this.selectedListFile) {
        this.listMessage = 'Выберите файл со списком ссылок.';
        return;
      }
      void this.flow.submitBatch(this.selectedListFile);
      return;
    }

    this.url.markAsTouched();
    this.flow.url = this.url.value;
    if (this.flow.sourceType === 'GIT_URL' && this.url.invalid) return;
    if (this.flow.sourceType === 'ARCHIVE' && (!this.flow.file || this.fileError)) {
      this.fileError ||= 'Выберите архив проекта.';
      return;
    }
    void this.flow.submit({
      type: this.flow.sourceType,
      url: this.url.value,
      file: this.flow.file,
      customCriteria: this.flow.criteria(),
      llmConfig: this.flow.buildLlmConfig(),
    });
  }
}