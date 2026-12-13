package com.fairbuy.service;

import java.util.List;
import com.fairbuy.ai.LiveAIProvider;
import com.fairbuy.core.SourceEntry;

public interface LiveCatalogLoader extends LiveAIProvider.CatalogLoader {
  @Override
  List<SourceEntry> effective();
}
