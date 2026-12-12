package com.virtualoffice;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class VirtualOfficeApplication {
    public static void main(String[] args) {
        SpringApplication.run(VirtualOfficeApplication.class, args);
    }
}
