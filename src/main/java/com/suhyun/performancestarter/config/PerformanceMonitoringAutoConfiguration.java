package com.suhyun.performancestarter.config;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.ComponentScan;

@AutoConfiguration
@EnableConfigurationProperties(PerformanceMonitoringProperties.class)
@ComponentScan(basePackages = "com.suhyun.performancestarter")
public class PerformanceMonitoringAutoConfiguration {
}
