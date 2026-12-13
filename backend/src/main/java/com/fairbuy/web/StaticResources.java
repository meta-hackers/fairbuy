package com.fairbuy.web;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.resource.PathResourceResolver;

@Configuration(proxyBeanMethods = false)
public class StaticResources implements WebMvcConfigurer {
  private final String frontend;
  private final String backoffice;

  public StaticResources(@Value("${fairbuy.frontend-dist:}") String frontend,
                         @Value("${fairbuy.backoffice-dir:}") String backoffice) {
    this.frontend = directory(frontend, "frontend/dist");
    this.backoffice = directory(backoffice, "backoffice");
  }

  private static String directory(String configured, String name) {
    Path path = configured.isBlank() ? Path.of(name) : Path.of(configured);
    if (configured.isBlank() && !Files.isDirectory(path)) path = Path.of("..", name);
    String uri = path.toAbsolutePath().normalize().toUri().toString();
    return uri.endsWith("/") ? uri : uri + "/";
  }

  @Override
  public void addViewControllers(ViewControllerRegistry registry) {
    registry.addRedirectViewController("/backoffice", "/backoffice/");
    registry.addViewController("/").setViewName("forward:/index.html");
    registry.addViewController("/backoffice/").setViewName("forward:/backoffice/index.html");
  }

  @Override
  public void addResourceHandlers(ResourceHandlerRegistry registry) {
    registry.addResourceHandler("/backoffice/**").addResourceLocations(backoffice)
        .setCacheControl(CacheControl.noStore()).resourceChain(false).addResolver(new PublicFiles(false));
    for (String folder : new String[]{"assets", "illustrations"}) {
      registry.addResourceHandler("/" + folder + "/**").addResourceLocations(frontend + folder + "/")
          .setCacheControl(CacheControl.maxAge(Duration.ofHours(1)).cachePublic())
          .resourceChain(false).addResolver(new PublicFiles(false));
    }
    registry.addResourceHandler("/**").addResourceLocations(frontend)
        .setCacheControl(CacheControl.noCache()).resourceChain(false).addResolver(new PublicFiles(true));
  }

  private static class PublicFiles extends PathResourceResolver {
    private final boolean spa;

    PublicFiles(boolean spa) { this.spa = spa; }

    @Override
    protected Resource getResource(String path, Resource location) throws IOException {
      if (Arrays.stream(path.split("/")).anyMatch(segment -> segment.startsWith("."))) return null;
      if (spa && (path.equals("api") || path.startsWith("api/"))) return null;
      Resource file = super.getResource(path, location);
      return file == null && spa ? super.getResource("index.html", location) : file;
    }
  }
}
