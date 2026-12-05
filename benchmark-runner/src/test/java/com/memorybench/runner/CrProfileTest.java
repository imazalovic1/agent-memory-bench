package com.memorybench.runner;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;

import java.util.List;
import java.util.Properties;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/** The cr profile repeats the cc tool rules (lists don't merge across profiles) and adds build/test. */
class CrProfileTest {

    private static List<String> allowed(String file) {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource(file));
        Properties p = yaml.getObject();
        return IntStream.range(0, 200)
                .mapToObj(i -> p.getProperty("runner.claude-code.allowed-tools[" + i + "]"))
                .takeWhile(v -> v != null)
                .toList();
    }

    @Test
    void crKeepsEveryCcRuleAndAddsBuildAndTest() {
        List<String> cc = allowed("application.yml");
        List<String> cr = allowed("application-cr.yml");
        assertThat(cc).isNotEmpty();
        assertThat(cr).containsAll(cc).contains("Bash(mvn -q -pl * compile *)", "Bash(mvn test *)");
    }
}
