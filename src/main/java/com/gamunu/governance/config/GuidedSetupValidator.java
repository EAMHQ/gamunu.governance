package com.gamunu.governance.config;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.slf4j.LoggerFactory;
import org.slf4j.Logger;

import java.net.URI;

@Configuration
@EnableConfigurationProperties(GamunuProperties.class)
public class GuidedSetupValidator implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(GuidedSetupValidator.class);
    private final GamunuProperties props;

    public GuidedSetupValidator(GamunuProperties props){
        this.props = props;
    }

    public void run(ApplicationArguments args){
        String upstreamUrl = props.upstream() != null ? props.upstream().baseUrl() : null;
        if (upstreamUrl == null || upstreamUrl.isBlank()){
           if (props.setup() != null && props.setup().guidedMode()){
               log.warn("""
                       ==========================================================================
                       [GAMUNU GUIDED SETUP MODE] Running with local evaluation defaults!
                       - Proxy Endpoint : http://localhost:8080/v1/chat/completions
                       - Next Step      : Set GAMUNU_UPSTREAM_BASE_URL (e.g., https://api.openai.com)
                                          and set GAMUNU_SETUP_GUIDED_MODE=false for production.
                        =========================================================================
                       """);
               return;
           }
           throw new IllegalStateException("""
                   [GAMUNU CONFIGURATION ERROR] Missing required setting: 'gamunu.upstream.base-url'
                   -> Why this matters : Gamunu Governance needs to know which LLM provider endpoint to forward approved traffic to.
                   -> How to fix it    : Set environment variable GAMUNU_UPSTREAM_BASE_URL=https://api.openai.com
                                         (Or set GAMUNU_SETUP_GUIDED_MODE=true to test locally first.)
                   """);
        }
        try{
            URI uri = URI.create(upstreamUrl);
            if(uri.getScheme() == null || (!uri.getScheme().equals("http") && !uri.getScheme().equals("https"))){
                throw new IllegalArgumentException("Scheme must be http or https");
            }
        } catch (Exception ex){
            throw new IllegalStateException("""
                    [GAMUNU CONFIGURATION ERROR] Invalid URL in 'gamunu.upstream.base-url': '%s'
                    -> Why this matters : Upstream routing requires a valid HTTP/HTTPS base URL without trailing garbage.
                    -> How to fix it    : Use a clean base URL like 'https://api.openai.com' or 'http://localhost:11434' (Ollama).
                    """.formatted(upstreamUrl));
        }

        log.info("Gamunu Governance initialized in [{}] mode -> Upstream: {}",props.deploymentMode(),upstreamUrl);
    }
}
