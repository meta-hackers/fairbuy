// Test fixture mirroring the demo catalog products used by ranking/missing tests.
// The Java backend's DemoAIProvider generates the same products at runtime;
// this helper keeps the TypeScript contract tests independent of any backend.
import { createHash } from 'node:crypto';
import type { DiscoveryContext, Product } from './shopping';

export function demoProductId(name: string): string {
  return createHash('sha256').update(name.toLowerCase().replace(/[^\p{L}\p{N}]/gu, '')).digest('hex').slice(0, 20);
}

export function demoProducts(context: DiscoveryContext): Product[] {
  const names = ['Aster 14', 'Kite Studio 15', 'Nori Air 13', 'Vale Pro 14', 'Moss Book 14', 'Fern Studio 14'];
  const summaries = [
    'A balanced refurbished notebook for everyday work.',
    'More memory and a larger screen, with extra weight.',
    'A small, light notebook with less memory.',
    'A premium notebook with room to grow.',
    'A compact notebook with a mid-range price.',
    'An everyday notebook with a little more storage.',
  ];
  const rams = [16, 32, 8, 32, 16, 16];
  const prices = [59000, 67000, 48000, 82000, 54000, 62000];
  const discarded = new Set(context.discardedProducts.map(p => p.id));
  return names.map((name, i) => ({
    id: demoProductId(name),
    name,
    summary: summaries[i],
    why: i === 0
      ? 'Its stated 16 GB RAM aligns with the example preference, with a complete fictional final price.'
      : 'An alternative trade-off in the synthetic catalog. No live recommendation is implied.',
    tradeoffs: [i === 2 ? 'Only 8 GB RAM; below the example preference.' : 'Battery health is unknown; verify it with the seller.'],
    imageUrl: null,
    offers: [0, 1].map(seller => {
      const evidence = [{ sourceType: 'user_input' as const, ref: 'Synthetic fixture \u2014 invented for offline preview', at: '2026-01-01T00:00:00.000Z' }];
      return {
        schemaVersion: 1 as const,
        id: `demo-${i}-${seller}`,
        category: 'laptop',
        mode: 'fixture' as const,
        provenanceUrl: '',
        fetchedAt: '2026-01-01T00:00:00.000Z',
        title: name,
        seller: seller ? 'Bright Parcel (fictional)' : 'Lantern Lane (fictional)',
        availability: 'available' as const,
        condition: { status: 'seller_claim' as const, value: 'refurbished' as const, evidence },
        price: { currency: context.config.currency, amountCents: prices[i] + seller * 1800 },
        attributes: { ramGb: { status: 'seller_claim' as const, value: { kind: 'number' as const, value: rams[i], unit: 'GB' }, evidence } },
        missing: ['Battery health', 'Warranty and returns'],
        evidence,
      };
    }),
  })).filter(p => !discarded.has(p.id));
}
