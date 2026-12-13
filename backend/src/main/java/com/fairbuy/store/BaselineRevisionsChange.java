package com.fairbuy.store;

import liquibase.change.custom.CustomTaskChange;
import liquibase.database.Database;
import liquibase.exception.CustomChangeException;
import liquibase.exception.SetupException;
import liquibase.exception.ValidationErrors;
import liquibase.resource.ResourceAccessor;

/**
 * Liquibase changeset (after 007): inserts a single baseline revision for
 * every session that pre-dates session_versions, preserving upgrade-time
 * state (converted legacy JSON sessions, else normalized child rows).
 */
public class BaselineRevisionsChange implements CustomTaskChange {

  @Override
  public void execute(Database database) throws CustomChangeException {
    try {
      LegacyMigrator.insertBaselines(LegacyMigrator.jdbcFor(database));
    } catch (RuntimeException e) {
      throw new CustomChangeException("Baseline revision insertion failed", e);
    }
  }

  @Override public String getConfirmationMessage() { return null; }
  @Override public void setUp() throws SetupException { }
  @Override public void setFileOpener(ResourceAccessor resourceAccessor) { }
  @Override public ValidationErrors validate(Database database) { return new ValidationErrors(); }
}
