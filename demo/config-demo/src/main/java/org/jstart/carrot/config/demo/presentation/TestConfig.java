package org.jstart.carrot.config.demo.presentation;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import java.util.List;

@Configuration
@ConfigurationProperties(prefix = "test.list")
public class TestConfig {
    private List<String> data;

    public List<String> getData() {
        return data;
    }

    public void setData(List<String> data) {
        this.data = data;
    }

    public TestConfig(List<String> data) {
        this.data = data;
    }
    public TestConfig() {
    }
}
