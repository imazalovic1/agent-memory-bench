package com.memorybench.runner;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class RunnerApplication {

    public static void main(String[] args) {
        // Exit with the runner's status so a Kubernetes Job is marked Complete / Failed correctly
        System.exit(SpringApplication.exit(SpringApplication.run(RunnerApplication.class, args)));
    }
}
