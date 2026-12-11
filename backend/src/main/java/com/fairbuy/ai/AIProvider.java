package com.fairbuy.ai;

import java.util.function.Consumer;
import java.util.function.Supplier;
import com.fairbuy.core.ChatMessage;
import com.fairbuy.core.DiscoveryContext;
import com.fairbuy.core.Product;
import com.fairbuy.core.ShoppingConfig;
import com.fairbuy.core.Validators;

public interface AIProvider {
  void ensureConfigured();

  Validators.ConversationResult converse(String phase, java.util.List<ChatMessage> messages, ShoppingConfig config);

  Validators.LearnedResult learn(DiscoveryContext context, String reason, Product product);

  DiscoveryResult discover(DiscoveryContext context, Consumer<DiscoveryResult> onProgress,
                             Consumer<String> onActivity, Supplier<Boolean> cancelled);

  SellerSearchResult findSellers(DiscoveryContext context, Product product,
                                   Consumer<SellerSearchResult> onProgress,
                                   Consumer<String> onActivity, Supplier<Boolean> cancelled);
}
