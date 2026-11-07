import { HttpErrorResponse } from '@angular/common/http';
import { signal } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { ActivatedRoute, convertToParamMap } from '@angular/router';
import { TranslateModule } from '@ngx-translate/core';
import { Observable, Subject, of, throwError } from 'rxjs';

import { LanguageService } from '../../../../../core/i18n/language.service';
import { AdminCatalogService } from '../../data-access/admin-catalog.service';
import type {
  AdminCatalogProduct,
  AdminCatalogProductDetail,
  AdminCatalogProductsResponse
} from '../../models/admin-catalog.model';
import { CatalogManagementPageComponent } from './catalog-management-page.component';

const DRAFT: AdminCatalogProduct = {
  id: 'draft-id',
  slug: 'draft-product',
  category: 'app',
  publicationStatus: 'Draft',
  featured: false,
  sortOrder: 1,
  publishedAtUtc: null,
  nameEn: 'Draft product',
  nameAr: 'منتج مسودة'
};

const PUBLISHED: AdminCatalogProduct = {
  ...DRAFT,
  id: 'published-id',
  slug: 'published-product',
  publicationStatus: 'Published',
  publishedAtUtc: '2026-08-12T09:30:00Z',
  nameEn: 'Published product',
  nameAr: 'منتج منشور'
};

const ARCHIVED: AdminCatalogProduct = {
  ...PUBLISHED,
  id: 'archived-id',
  slug: 'archived-product',
  publicationStatus: 'Archived',
  nameEn: 'Archived product',
  nameAr: 'منتج مؤرشف'
};

const RESPONSE: AdminCatalogProductsResponse = {
  items: [DRAFT, PUBLISHED, ARCHIVED],
  total: 3
};

const DETAIL: AdminCatalogProductDetail = {
  ...PUBLISHED,
  localizations: {
    en: {
      name: PUBLISHED.nameEn,
      shortDescription: 'Short',
      description: 'Description',
      displayStatus: null,
      platforms: [],
      technologies: []
    },
    ar: {
      name: PUBLISHED.nameAr,
      shortDescription: 'مختصر',
      description: 'الوصف',
      displayStatus: null,
      platforms: [],
      technologies: []
    }
  },
  links: []
};

interface CatalogServiceStub {
  getProducts: ReturnType<typeof vi.fn>;
  publishProduct: ReturnType<typeof vi.fn>;
  archiveProduct: ReturnType<typeof vi.fn>;
}

function configure() {
  const catalog: CatalogServiceStub = {
    getProducts: vi.fn(() => of(RESPONSE)),
    publishProduct: vi.fn(() => of(DETAIL)),
    archiveProduct: vi.fn(() => of({
      ...DETAIL,
      publicationStatus: 'Archived'
    }))
  };

  TestBed.configureTestingModule({
    imports: [CatalogManagementPageComponent, TranslateModule.forRoot()],
    providers: [
      { provide: AdminCatalogService, useValue: catalog },
      { provide: LanguageService, useValue: { language: signal('en') } },
      {
        provide: ActivatedRoute,
        useValue: {
          snapshot: { queryParamMap: convertToParamMap({}) }
        }
      }
    ]
  });

  const fixture = TestBed.createComponent(CatalogManagementPageComponent);
  fixture.detectChanges();
  return { fixture, component: fixture.componentInstance, catalog };
}

describe('CatalogManagementPageComponent lifecycle actions', () => {
  it('shows Publish for Draft, Archive for Published, and neither for Archived', () => {
    const { fixture } = configure();
    const element = fixture.nativeElement as HTMLElement;

    expect(element.querySelectorAll('.catalog-table__edit')).toHaveLength(1);
    expect(element.querySelectorAll('.catalog-table__lifecycle--publish')).toHaveLength(1);
    expect(element.querySelectorAll('.catalog-table__lifecycle--archive')).toHaveLength(1);
    expect(element.querySelectorAll('.catalog-table__edit-unavailable')).toHaveLength(2);
  });

  it('prevents duplicate publish requests and refreshes after success', () => {
    const publish = new Subject<AdminCatalogProductDetail>();
    const { component, catalog } = configure();
    catalog.publishProduct.mockReturnValue(publish);

    component.requestLifecycle(DRAFT, 'publish');
    component.confirmLifecycle();
    component.confirmLifecycle();

    expect(catalog.publishProduct).toHaveBeenCalledTimes(1);
    expect(component.isPending(DRAFT, 'publish')).toBe(true);

    publish.next(DETAIL);
    publish.complete();

    expect(component.lifecyclePending()).toBeNull();
    expect(component.lifecycleConfirmation()).toBeNull();
    expect(component.success()).toBe('published');
    expect(catalog.getProducts).toHaveBeenCalledTimes(2);
  });

  it.each([
    [409, PUBLISHED, 'archive', 'conflict'],
    [422, DRAFT, 'publish', 'publishValidation']
  ] as const)(
    'maps lifecycle HTTP %s to safe feedback',
    (status, product, action, key) => {
      const { component, catalog } = configure();
      const error = throwError(() => new HttpErrorResponse({ status }));
      const operation = action === 'publish'
        ? catalog.publishProduct
        : catalog.archiveProduct;
      operation.mockReturnValue(error as Observable<AdminCatalogProductDetail>);

      component.requestLifecycle(product, action);
      component.confirmLifecycle();

      expect(component.lifecycleError()).toBe(
        `auth.management.catalogWorkspace.lifecycle.errors.${key}`
      );
      expect(component.lifecyclePending()).toBeNull();
      expect(catalog.getProducts).toHaveBeenCalledTimes(status === 409 ? 2 : 1);
    }
  );
});
