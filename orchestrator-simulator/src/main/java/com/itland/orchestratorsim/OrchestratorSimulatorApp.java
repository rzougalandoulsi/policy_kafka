package com.itland.orchestratorsim;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

import java.util.HashMap;
import java.util.Map;

/** Runs the Orchestrator stand-in as a tiny Spring Boot app for docker-compose. Not for production. */
@SpringBootApplication
public class OrchestratorSimulatorApp {

  public static void main(String[] args) {
    SpringApplication.run(OrchestratorSimulatorApp.class, args);
  }

  @Bean(initMethod = "start", destroyMethod = "stop")
  public OrchestratorSimulator simulator(Environment env) {
    Map<String, Object> security = new HashMap<>();
    String protocol = env.getProperty("simulator.security-protocol", "");
    if (!protocol.isBlank()) {
      security.put("security.protocol", protocol);
      security.put("sasl.mechanism", env.getProperty("simulator.sasl-mechanism", "PLAIN"));
      security.put("sasl.jaas.config", env.getProperty("simulator.sasl-jaas-config", ""));
    }
    return new OrchestratorSimulator(
        env.getProperty("simulator.bootstrap-servers", "localhost:9092"),
        env.getProperty("simulator.schema-registry-url", "http://localhost:8081"),
        new OrchestratorSimulator.Topics(
            env.getProperty("simulator.requests-topic", "requests.manifest"),
            env.getProperty("simulator.response-topic", "response.manifest"),
            env.getProperty("simulator.changes-topic", "teams.changes"),
            env.getProperty("simulator.status-topic", "request.status"),
            env.getProperty("simulator.repo-manifest-topic", "teams.repo.manifest")),
        security);
  }
}
