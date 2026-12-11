package ltm.lb.balancer.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import com.google.gson.JsonParseException;

import ltm.lb.common.util.Json;

public final class ConfigLoader {
    /** Thrown with every validation problem. */
    public static final class ConfigException extends Exception {
        private final List<String> problems;

        public ConfigException(List<String> problems) {
            super(String.join("; ", problems));
            this.problems = problems;
        }

        public List<String> problems() {
            return problems;
        }
    }

    private ConfigLoader() {
    }

    public static LbConfig load(Path path) throws ConfigException {
        String text;
        try {
            text = Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new ConfigException(List.of("cannot read config file " + path.toAbsolutePath() + ": " + e.getMessage()));
        }
        return parse(text);
    }

    public static LbConfig parse(String json) throws ConfigException {
        LbConfig c;
        try {
            c = Json.fromJson(json, LbConfig.class);
        } catch (JsonParseException | IllegalStateException | NumberFormatException e) {
            throw new ConfigException(List.of("invalid JSON: " + e.getMessage()));
        }
        if (c == null) {
            throw new ConfigException(List.of("config file is empty"));
        }
        List<String> problems = ConfigValidator.validate(c);
        if (!problems.isEmpty()) {
            throw new ConfigException(problems);
        }
        c.scoring.weights = c.scoring.weights.normalized();
        return c;
    }
}
