package com.fairbuy.store;

import com.fairbuy.core.SourceEntry;
import java.util.List;

public interface SourceCatalogRepository {
  Store.PersistedSourceCatalog loadSourceCatalog();
  void replaceSourceCatalog(Store.PersistedSourceCatalog catalog);
}
