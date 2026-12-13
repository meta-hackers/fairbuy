package com.fairbuy;

import com.fairbuy.config.NativeRuntimeHints;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.context.annotation.ImportRuntimeHints;

@SpringBootApplication(exclude = {DataSourceAutoConfiguration.class})
@ImportRuntimeHints(NativeRuntimeHints.class)
public class FairBuyApplication {
  public static void main(String[] args) {
    SpringApplication.run(FairBuyApplication.class, args);
  }
}
