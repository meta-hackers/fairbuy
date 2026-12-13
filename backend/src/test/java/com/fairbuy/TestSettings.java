package com.fairbuy;

import java.util.Map;
import com.fairbuy.config.Settings;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.validation.ValidationBindHandler;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;

/** Bind application defaults without reading developer credentials or process variables. */
final class TestSettings {
  private static final LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
  static { validator.afterPropertiesSet(); }

  static Settings fromMap(Map<String, String> overrides) {
    var yaml = new YamlPropertiesFactoryBean();
    yaml.setResources(new ClassPathResource("application.yml"));
    var env = new MockEnvironment();
    yaml.getObject().forEach((key, value) -> env.setProperty(key.toString(), value.toString()));
    overrides.forEach(env::setProperty);
    return Binder.get(env).bind("fairbuy", Bindable.of(Settings.class),
        new ValidationBindHandler(validator)).get();
  }
}
