package com.stt.harness;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class StreamingHarnessApplication {

    public static void main(String[] args) {
        SpringApplication.run(StreamingHarnessApplication.class, args);
    }
}
