import { NgTemplateOutlet } from '@angular/common';
import {
  afterNextRender,
  ChangeDetectionStrategy,
  ElementRef,
  Injector,
  viewChild,
  Component,
  computed,
  inject,
  signal
} from '@angular/core';
import { HttpErrorResponse } from '@angular/common/http';
import { FormsModule } from '@angular/forms';
import { ActivatedRoute, RouterLink } from '@angular/router';
import { TranslateModule } from '@ngx-translate/core';
import { finalize } from 'rxjs';

import { LanguageService } from '../../../../../core/i18n/language.service';
import { AdminCatalogService } from '../../data-access/admin-catalog.service';
import {
  AdminCatalogCategory,
  AdminCatalogProduct,
  AdminPublicationStatus
} from '../../models/admin-catalog.model';

type FeaturedFilter = 'all' | 'featured' | 'standard';
type LifecycleAction = 'publish' | 'archive';
type SuccessState = 'created' | 'updated' | 'published' | 'archived';

interface LifecycleConfirmation {
  readonly action: LifecycleAction;
  readonly product: AdminCatalogProduct;
}

@Component({
  selector: 'bgp-catalog-management-page',
  standalone: true,
  imports: [FormsModule, NgTemplateOutlet, RouterLink, TranslateModule],
  templateUrl: './catalog-management-page.component.html',
  styleUrl: './catalog-management-page.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush
})
export class CatalogManagementPageComponent {
  private readonly catalog = inject(AdminCatalogService);
  private readonly route = inject(ActivatedRoute);
  readonly language = inject(LanguageService);
  private readonly injector = inject(Injector);
  private readonly host = inject<ElementRef<HTMLElement>>(ElementRef);
  private readonly dialog = viewChild.required<ElementRef<HTMLDialogElement>>('confirmationDialog');
  private trigger: HTMLElement | null = null;

  readonly products = signal<readonly AdminCatalogProduct[]>([]);
  readonly loading = signal(false);
  readonly error = signal<string | null>(null);
  readonly total = signal(0);
  readonly success = signal<SuccessState | null>(
    this.readSavedState()
  );
  readonly lifecycleConfirmation = signal<LifecycleConfirmation | null>(null);
  readonly lifecyclePending = signal<LifecycleConfirmation | null>(null);
  readonly feedbackProductId = signal<string | null>(null);
  readonly feedbackInRow = computed(() =>
    this.products().some(product => product.id === this.feedbackProductId())
  );
  readonly lifecycleError = signal<string | null>(null);

  search = '';
  category: AdminCatalogCategory | '' = '';
  status: AdminPublicationStatus | '' = '';
  featured: FeaturedFilter = 'all';

  readonly hasProducts = computed(() => this.products().length > 0);

  readonly summary = computed(() => {
    const values = this.products();

    return {
      published: values.filter(
        (product) => product.publicationStatus === 'Published'
      ).length,
      draft: values.filter(
        (product) => product.publicationStatus === 'Draft'
      ).length,
      archived: values.filter(
        (product) => product.publicationStatus === 'Archived'
      ).length
    };
  });

  constructor() {
    this.load();
  }

  load(returnToId?: string): void {
    this.loading.set(true);
    this.error.set(null);

    this.catalog
      .getProducts({
        search: this.search || undefined,
        category: this.category || undefined,
        status: this.status || undefined,
        featured:
          this.featured === 'all'
            ? undefined
            : this.featured === 'featured'
      })
      .pipe(finalize(() => this.loading.set(false)))
      .subscribe({
        next: (response) => {
          this.products.set(response.items);
          this.total.set(response.total);
          if (returnToId) this.focusResult(returnToId);
        },
        error: (error: HttpErrorResponse) => {
          this.products.set([]);
          this.total.set(0);

          this.error.set(
            error.status === 401 || error.status === 403
              ? 'auth.management.catalogWorkspace.errors.forbidden'
              : 'auth.management.catalogWorkspace.errors.load'
          );
        }
      });
  }

  resetFilters(): void {
    this.search = '';
    this.category = '';
    this.status = '';
    this.featured = 'all';
    this.load();
  }

  requestLifecycle(
    product: AdminCatalogProduct,
    action: LifecycleAction,
    trigger?: EventTarget | null
  ): void {
    if (this.lifecyclePending() || this.lifecycleConfirmation()) return;
    if (product.publicationStatus !== (action === 'publish' ? 'Draft' : 'Published')) return;
    this.trigger = trigger instanceof HTMLElement ? trigger : null;

    this.success.set(null);
    this.lifecycleError.set(null);
    this.lifecycleConfirmation.set({ product, action });
    afterNextRender(() => {
      if (!this.lifecycleConfirmation()) return;
      const dialog = this.dialog().nativeElement;
      dialog.showModal?.();
      dialog.querySelector<HTMLButtonElement>('.secondary')?.focus();
    }, { injector: this.injector });
  }

  cancelLifecycle(): void {
    if (!this.lifecyclePending()) {
      this.dismissConfirmation();
      this.trigger?.focus();
    }
  }

  confirmLifecycle(): void {
    const confirmation = this.lifecycleConfirmation();
    if (!confirmation || this.lifecyclePending()) return;

    this.lifecycleError.set(null);
    this.lifecyclePending.set(confirmation);
    this.feedbackProductId.set(confirmation.product.id);
    const operation = confirmation.action === 'publish'
      ? this.catalog.publishProduct(confirmation.product.id)
      : this.catalog.archiveProduct(confirmation.product.id);

    operation
      .pipe(finalize(() => this.lifecyclePending.set(null)))
      .subscribe({
        next: () => {
          this.dismissConfirmation();
          this.success.set(
            confirmation.action === 'publish' ? 'published' : 'archived'
          );
          this.load(confirmation.product.id);
        },
        error: (error: HttpErrorResponse) => {
          this.dismissConfirmation();
          this.lifecycleError.set(this.lifecycleErrorKey(error));
          if (error.status === 404 || error.status === 409) this.load(confirmation.product.id);
          else this.focusResult(confirmation.product.id);
        }
      });
  }

  private dismissConfirmation(): void {
    this.dialog().nativeElement.close?.();
    this.lifecycleConfirmation.set(null);
  }

  private focusResult(id: string): void {
    afterNextRender(() => {
      const host = this.host.nativeElement;
      const row = Array.from(host.querySelectorAll<HTMLElement>('[data-product-id]'))
        .find(element => element.dataset['productId'] === id);
      const target = row?.querySelector<HTMLElement>('.catalog-product strong')
        ?? host.querySelector<HTMLElement>('h1');
      target?.focus();
    }, { injector: this.injector });
  }

  isPending(product: AdminCatalogProduct, action: LifecycleAction): boolean {
    const pending = this.lifecyclePending();
    return pending?.product.id === product.id && pending.action === action;
  }

  displayName(product: AdminCatalogProduct): string {
    const preferred =
      this.language.language() === 'ar'
        ? product.nameAr
        : product.nameEn;

    return preferred || product.nameEn || product.nameAr || product.slug;
  }

  categoryKey(category: AdminCatalogCategory): string {
    return `auth.management.catalogWorkspace.categories.${category}`;
  }

  statusKey(status: AdminPublicationStatus): string {
    return `auth.management.catalogWorkspace.statuses.${status}`;
  }

  private readSavedState(): SuccessState | null {
    const value = this.route.snapshot.queryParamMap.get('saved');
    return value === 'created' || value === 'updated' ? value : null;
  }

  private lifecycleErrorKey(error: HttpErrorResponse): string {
    switch (error.status) {
      case 401:
      case 403:
        return 'auth.management.catalogWorkspace.lifecycle.errors.forbidden';
      case 404:
        return 'auth.management.catalogWorkspace.lifecycle.errors.notFound';
      case 409:
        return 'auth.management.catalogWorkspace.lifecycle.errors.conflict';
      case 422:
        return 'auth.management.catalogWorkspace.lifecycle.errors.publishValidation';
      default:
        return 'auth.management.catalogWorkspace.lifecycle.errors.server';
    }
  }
}
