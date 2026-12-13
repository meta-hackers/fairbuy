package com.fairbuy.config;

import com.fairbuy.ai.DiscoveryResult;
import com.fairbuy.ai.SellerSearchResult;
import com.fairbuy.core.AskQuestion;
import com.fairbuy.core.AttrValue;
import com.fairbuy.core.ChatMessage;
import com.fairbuy.core.ComparisonResult;
import com.fairbuy.core.Constraint;
import com.fairbuy.core.DiscoveryActivity;
import com.fairbuy.core.DiscoveryContext;
import com.fairbuy.core.DiscoveryRound;
import com.fairbuy.core.DroppedOffer;
import com.fairbuy.core.Evidence;
import com.fairbuy.core.Feedback;
import com.fairbuy.core.Field;
import com.fairbuy.core.FinalPrice;
import com.fairbuy.core.InstantClassification;
import com.fairbuy.core.MissingExplanation;
import com.fairbuy.core.Offer;
import com.fairbuy.core.Product;
import com.fairbuy.core.Requirement;
import com.fairbuy.core.SellerMarket;
import com.fairbuy.core.SellerSearch;
import com.fairbuy.core.ShoppingConfig;
import com.fairbuy.core.ShoppingLocation;
import com.fairbuy.core.ShoppingSession;
import com.fairbuy.core.SourceEntry;
import com.fairbuy.core.SourceInfo;
import com.fairbuy.core.Validators;
import com.fairbuy.diagnostics.DiagnosticEvent;
import com.fairbuy.diagnostics.DiagnosticStore;
import com.fairbuy.diagnostics.UsageEvent;
import com.fairbuy.service.SourceCatalogService;
import com.fairbuy.store.BaselineRevisionsChange;
import com.fairbuy.store.DropLegacyDataColumnChange;
import com.fairbuy.store.LegacyDataConversionChange;
import com.fairbuy.store.Store;
import java.util.List;
import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;

/**
 * GraalVM native-image hints for the parts of this application that reflection
 * reaches at runtime and Spring AOT cannot infer on its own:
 *
 * <ul>
 *   <li>Jackson (tools.jackson) databind serializes/deserializes the core
 *       session graph — public-field POJOs, the sealed {@code Field}/{@code AttrValue}
 *       polymorphic types, records returned by controllers, and
 *       {@code JsonUtils.deepCopy} round-trips of stored snapshots. Every type
 *       below gets full field/method/constructor reflection so databind behaves
 *       exactly as on the JVM.</li>
 *   <li>Liquibase instantiates the three custom changeset classes by name from
 *       {@code db/changelog/db.changelog-master.yaml}; they need public
 *       constructors registered.</li>
 *   <li>Classpath resources read at runtime: the Liquibase changelog and SQL
 *       migrations, and {@code product-illustrations.json}.</li>
 * </ul>
 *
 * <p>Third-party libraries (Spring, Tomcat, pgjdbc, HikariCP, HttpClient 5,
 * SnakeYAML, Liquibase internals) are covered by Spring AOT hints plus the
 * GraalVM reachability-metadata repository, which the native-maven-plugin
 * merges in via its {@code add-reachability-metadata} goal when {@code -Pnative}
 * is active. Add types here whenever a new Jackson-serialized type is
 * introduced; prefer this registrar over ad-hoc {@code reflect-config.json}.
 *
 * <p>Third-party reflection that neither AOT hints nor the metadata
 * repository cover (notably Liquibase's reflective changelog parsing and
 * SnakeYAML bean access) is collected with the GraalVM tracing agent on the
 * JVM — run the fat jar with {@code -agentlib:native-image-agent} against a
 * fresh and an already-migrated PostgreSQL, exercising the API — and committed
 * as {@code META-INF/native-image/com.fairbuy/fairbuy-backend/reflect-config.json}
 * + {@code resource-config.json} (Spring and {@code com.fairbuy} entries
 * filtered out, as hints above cover them). Regenerate that pair the same way
 * if Liquibase major-upgrades or new reflective paths are added; classic
 * filenames are used so the native-maven-plugin's generated
 * {@code reachability-metadata.json} never overwrites them.
 *
 * <p>Primitive {@code boolean} DTO fields must also declare a setter
 * ({@code setX(boolean)}): Jackson 3 sets fields through a MethodHandle whose
 * adaptation corrupts {@code Boolean} into {@code Integer} on GraalVM native
 * images (oracle/graal#12596, fixed upstream only in post-25.0.2 builds),
 * while the setter-method path works. Record boolean components are
 * unaffected (canonical-constructor access). Revisit when the pinned GraalVM
 * GA includes the fix.
 */
public class NativeRuntimeHints implements RuntimeHintsRegistrar {

  private static final MemberCategory[] JACKSON_CATEGORIES = {
      MemberCategory.PUBLIC_FIELDS,
      MemberCategory.DECLARED_FIELDS,
      MemberCategory.ACCESS_PUBLIC_FIELDS,
      MemberCategory.ACCESS_DECLARED_FIELDS,
      MemberCategory.INTROSPECT_PUBLIC_CONSTRUCTORS,
      MemberCategory.INTROSPECT_DECLARED_CONSTRUCTORS,
      MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS,
      MemberCategory.INVOKE_DECLARED_CONSTRUCTORS,
      MemberCategory.INTROSPECT_PUBLIC_METHODS,
      MemberCategory.INTROSPECT_DECLARED_METHODS,
      MemberCategory.INVOKE_PUBLIC_METHODS,
      MemberCategory.INVOKE_DECLARED_METHODS,
      MemberCategory.PUBLIC_CLASSES,
      MemberCategory.DECLARED_CLASSES
  };

  private static final List<Class<?>> JACKSON_TYPES = List.of(
      // Core session graph (stored as JSONB snapshots, returned by the API,
      // deep-copied through JsonUtils).
      ShoppingSession.class,
      ShoppingConfig.class,
      Requirement.class,
      ChatMessage.class,
      AskQuestion.class,
      AskQuestion.Option.class,
      Feedback.class,
      DiscoveryRound.class,
      DiscoveryContext.class,
      DiscoveryActivity.class,
      DroppedOffer.class,
      MissingExplanation.class,
      Product.class,
      Product.Illustration.class,
      Offer.class,
      SellerMarket.class,
      FinalPrice.class,
      Evidence.class,
      Constraint.class,
      ComparisonResult.class,
      ComparisonResult.Excluded.class,
      ComparisonResult.ConstraintResult.class,
      ComparisonResult.Components.class,
      ComparisonResult.RankedOffer.class,
      ComparisonResult.RankedPrice.class,
      SellerSearch.class,
      ShoppingLocation.class,
      SourceInfo.class,
      SourceEntry.class,
      InstantClassification.class,
      InstantClassification.NamedValue.class,
      InstantClassification.Budget.class,
      InstantClassification.Condition.class,
      InstantClassification.RequirementHint.class,
      // Sealed polymorphic values (Field<T> by "status", AttrValue by "kind").
      Field.class,
      Field.Verified.class,
      Field.SellerClaim.class,
      Field.Estimate.class,
      Field.Unknown.class,
      AttrValue.class,
      AttrValue.NumberVal.class,
      AttrValue.EnumVal.class,
      AttrValue.BoolVal.class,
      AttrValue.TextVal.class,
      // AI structured-output results (serialized to model providers / clients).
      DiscoveryResult.class,
      SellerSearchResult.class,
      // Internal parse results in Validators.
      Validators.LearnInput.class,
      Validators.ConversationResult.class,
      Validators.LearnedResult.class,
      Validators.ExtractedAttribute.class,
      Validators.ExtractedOffer.class,
      Validators.ExtractedProduct.class,
      Validators.Extraction.class,
      Validators.SellerExtraction.class,
      com.fairbuy.web.Requests.ImageUnavailable.class,
      com.fairbuy.web.Requests.BrowserError.class,
      // Diagnostics / usage records surfaced by the backoffice API.
      DiagnosticEvent.class,
      DiagnosticEvent.Scope.class,
      UsageEvent.class,
      DiagnosticStore.Query.class,
      DiagnosticStore.ListResult.class,
      // Store records returned by admin endpoints.
      Store.Job.class,
      Store.SessionRevision.class,
      Store.SessionSummary.class,
      Store.ListResult.class,
      Store.PersistedSourceCatalog.class,
      // Admin sources endpoint payload.
      SourceCatalogService.CatalogStatus.class,
      // Settings value records (parsed from BACKOFFICE_ADMINS / price table JSON).
      Settings.Admins.class,
      Settings.Prices.class,
      Settings.Admin.class,
      Settings.Rates.class
  );

  private static final List<Class<?>> LIQUIBASE_CUSTOM_CHANGES = List.of(
      LegacyDataConversionChange.class,
      BaselineRevisionsChange.class,
      DropLegacyDataColumnChange.class
  );

  /**
   * JDK types databind instantiates reflectively when materializing
   * {@code Object}/Map/List-typed values (the jackson-databind reachability
   * metadata is empty, so nothing covers these): default constructors of the
   * standard collection implementations plus BigDecimal/BigInteger.
   */
  private static final List<Class<?>> JACKSON_INSTANTIATED_TYPES = List.of(
      java.util.ArrayList.class,
      java.util.LinkedList.class,
      java.util.HashMap.class,
      java.util.LinkedHashMap.class,
      java.util.TreeMap.class,
      java.util.HashSet.class,
      java.util.LinkedHashSet.class,
      java.util.TreeSet.class,
      java.math.BigDecimal.class,
      java.math.BigInteger.class
  );

  /** Jackson annotations read reflectively from our DTOs at runtime. */
  private static final List<Class<?>> JACKSON_ANNOTATIONS = List.of(
      com.fasterxml.jackson.annotation.JsonIgnoreProperties.class,
      com.fasterxml.jackson.annotation.JsonInclude.class,
      com.fasterxml.jackson.annotation.JsonTypeInfo.class,
      com.fasterxml.jackson.annotation.JsonSubTypes.class,
      com.fasterxml.jackson.annotation.JsonSubTypes.Type.class
  );

  @Override
  public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
    for (Class<?> type : JACKSON_TYPES) {
      hints.reflection().registerType(type, JACKSON_CATEGORIES);
    }
    for (Class<?> type : JACKSON_INSTANTIATED_TYPES) {
      hints.reflection().registerType(type,
          MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS,
          MemberCategory.INTROSPECT_PUBLIC_CONSTRUCTORS,
          MemberCategory.INVOKE_DECLARED_CONSTRUCTORS,
          MemberCategory.INTROSPECT_DECLARED_CONSTRUCTORS);
    }
    for (Class<?> type : JACKSON_ANNOTATIONS) {
      hints.reflection().registerType(type, JACKSON_CATEGORIES);
    }
    for (Class<?> type : LIQUIBASE_CUSTOM_CHANGES) {
      hints.reflection().registerType(type,
          MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS,
          MemberCategory.INTROSPECT_PUBLIC_CONSTRUCTORS,
          MemberCategory.PUBLIC_CLASSES,
          MemberCategory.DECLARED_CLASSES);
    }
    hints.resources().registerPattern("db/changelog/db.changelog-master.yaml");
    hints.resources().registerPattern("db/migration/*.sql");
    hints.resources().registerPattern("product-illustrations.json");
    hints.resources().registerPattern("application.yml");
  }
}
