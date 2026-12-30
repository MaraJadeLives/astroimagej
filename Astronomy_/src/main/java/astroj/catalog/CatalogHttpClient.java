package astroj.catalog;

import ij.Prefs;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Shared HTTP client and mirror-fallback helper for astronomical catalog services
 * (SIMBAD, Sesame, VizieR, and NASA Exoplanet Archive).
 * <p>
 * Mirrors are ordered according to the user's {@code coords.useHarvard} preference
 * and automatically retried in order when a server times out, returns a non-2xx
 * HTTP status, throws an I/O error, or returns an HTML error page in place of
 * structured ASCII/TSV data. Proxy configuration is read from the existing
 * {@code coords.useProxy}, {@code coords.proxyAddress}, and {@code coords.proxyPort}
 * preferences.
 */
public final class CatalogHttpClient {
    public static final String SIMBAD_HARVARD = "https://simbad.cfa.harvard.edu/simbad/";
    public static final String SIMBAD_CDS = "https://simbad.cds.unistra.fr/simbad/";
    public static final String SIMBAD_IDIA = "https://simbad.idia.ac.za/simbad/";
    public static final String SIMBAD_STRASBG_LEGACY = "https://simbad.u-strasbg.fr/simbad/";

    public static final String SESAME_HARVARD = "https://vizier.cfa.harvard.edu/viz-bin/nph-sesame/-oI/SNV?";
    public static final String SESAME_CDS = "https://cds.unistra.fr/cgi-bin/nph-sesame/-oI/SNV?";
    public static final String SESAME_IDIA = "https://vizier.idia.ac.za/viz-bin/nph-sesame/-oI/SNV?";

    public static final String VIZIER_HARVARD = "https://vizier.cfa.harvard.edu/viz-bin/";
    public static final String VIZIER_CDS = "https://vizier.cds.unistra.fr/viz-bin/";
    public static final String VIZIER_IDIA = "https://vizier.idia.ac.za/viz-bin/";
    public static final String VIZIER_NAO = "https://vizier.nao.ac.jp/viz-bin/";
    public static final String VIZIER_STRASBG_LEGACY = "https://vizier.u-strasbg.fr/viz-bin/";

    public static final String EXOPLANET_ARCHIVE_TAP = "https://exoplanetarchive.ipac.caltech.edu/TAP/sync";

    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(8);
    public static final Duration DEFAULT_READ_TIMEOUT = Duration.ofSeconds(12);

    private static final String USER_AGENT = "AstroImageJ-CatalogClient/1.0";

    private CatalogHttpClient() {
    }

    @FunctionalInterface
    public interface HttpFetcher {
        HttpResult fetch(URI uri, String postFormBody, Duration connectTimeout, Duration readTimeout) throws IOException;
    }

    public record HttpResult(int statusCode, String contentType, String body) {
        public boolean isSuccess() {
            return statusCode >= 200 && statusCode < 300;
        }

        public boolean looksLikeHtml() {
            if (contentType != null && contentType.toLowerCase(Locale.ROOT).contains("text/html")) {
                return true;
            }
            if (body == null) {
                return false;
            }
            String trimmed = body.stripLeading();
            if (trimmed.isEmpty()) {
                return false;
            }
            String prefix = trimmed.substring(0, Math.min(trimmed.length(), 256)).toLowerCase(Locale.ROOT);
            return prefix.startsWith("<!doctype html") || prefix.startsWith("<html") || prefix.contains("<title>page unavailable");
        }
    }

    public record MirrorAttempt(String mirror, boolean succeeded, String detail) {
    }

    public record MirrorResponse(String mirror, String body, List<MirrorAttempt> attempts) {
        public boolean isSuccess() {
            return mirror != null && body != null;
        }

        public String summaryOfFailures() {
            StringBuilder sb = new StringBuilder();
            for (MirrorAttempt attempt : attempts) {
                if (!attempt.succeeded()) {
                    if (!sb.isEmpty()) {
                        sb.append("; ");
                    }
                    sb.append(hostOf(attempt.mirror())).append(": ").append(attempt.detail());
                }
            }
            return sb.toString();
        }
    }

    public static HttpFetcher defaultFetcher() {
        return CatalogHttpClient::fetchWithJdkClient;
    }

    /**
     * Returns SIMBAD base URLs ordered by the user's {@code coords.useHarvard} preference.
     */
    public static List<String> getSimbadMirrors() {
        return getSimbadMirrors(readUseHarvardPreference(true));
    }

    public static List<String> getSimbadMirrors(boolean preferHarvard) {
        if (preferHarvard) {
            return List.of(SIMBAD_HARVARD, SIMBAD_CDS, SIMBAD_IDIA, SIMBAD_STRASBG_LEGACY);
        }
        return List.of(SIMBAD_CDS, SIMBAD_HARVARD, SIMBAD_IDIA, SIMBAD_STRASBG_LEGACY);
    }

    /**
     * Returns Sesame name-resolver URL prefixes ordered by {@code coords.useHarvard}.
     */
    public static List<String> getSesameMirrors() {
        return getSesameMirrors(readUseHarvardPreference(true));
    }

    public static List<String> getSesameMirrors(boolean preferHarvard) {
        if (preferHarvard) {
            return List.of(SESAME_HARVARD, SESAME_CDS, SESAME_IDIA);
        }
        return List.of(SESAME_CDS, SESAME_HARVARD, SESAME_IDIA);
    }

    /**
     * Returns VizieR base URLs ordered by {@code coords.useHarvard}.
     */
    public static List<String> getVizierMirrors() {
        return getVizierMirrors(readUseHarvardPreference(true));
    }

    public static List<String> getVizierMirrors(boolean preferHarvard) {
        if (preferHarvard) {
            return List.of(VIZIER_HARVARD, VIZIER_CDS, VIZIER_IDIA, VIZIER_NAO, VIZIER_STRASBG_LEGACY);
        }
        return List.of(VIZIER_CDS, VIZIER_HARVARD, VIZIER_IDIA, VIZIER_NAO, VIZIER_STRASBG_LEGACY);
    }

    public static boolean readUseHarvardPreference(boolean defaultValue) {
        try {
            return Prefs.get("coords.useHarvard", defaultValue);
        } catch (Throwable ignored) {
            return defaultValue;
        }
    }

    public static String hostOf(String urlOrMirror) {
        try {
            URI uri = URI.create(urlOrMirror);
            return uri.getHost() != null ? uri.getHost() : urlOrMirror;
        } catch (Exception ignored) {
            return urlOrMirror;
        }
    }

    /**
     * Executes a GET request across the given mirror list, falling back on errors,
     * non-2xx responses, HTML error pages, or bodies rejected by {@code bodyValidator}.
     */
    public static MirrorResponse fetchWithFallback(
            List<String> mirrors,
            Function<String, String> urlBuilder,
            Predicate<String> bodyValidator,
            HttpFetcher fetcher,
            Duration connectTimeout,
            Duration readTimeout
    ) {
        return executeWithFallback(mirrors, urlBuilder, null, bodyValidator, fetcher, connectTimeout, readTimeout);
    }

    /**
     * Executes a POST (application/x-www-form-urlencoded) or GET request across mirrors with fallback.
     */
    public static MirrorResponse executeWithFallback(
            List<String> mirrors,
            Function<String, String> urlBuilder,
            String postFormBody,
            Predicate<String> bodyValidator,
            HttpFetcher fetcher,
            Duration connectTimeout,
            Duration readTimeout
    ) {
        Objects.requireNonNull(mirrors, "mirrors");
        Objects.requireNonNull(urlBuilder, "urlBuilder");
        HttpFetcher activeFetcher = fetcher != null ? fetcher : defaultFetcher();
        Duration cTimeout = connectTimeout != null ? connectTimeout : DEFAULT_CONNECT_TIMEOUT;
        Duration rTimeout = readTimeout != null ? readTimeout : DEFAULT_READ_TIMEOUT;

        List<MirrorAttempt> attempts = new ArrayList<>(mirrors.size());
        for (String mirror : mirrors) {
            String fullUrl;
            try {
                fullUrl = urlBuilder.apply(mirror);
                URI uri = URI.create(fullUrl);
                HttpResult result = activeFetcher.fetch(uri, postFormBody, cTimeout, rTimeout);
                if (!result.isSuccess()) {
                    attempts.add(new MirrorAttempt(mirror, false, "HTTP " + result.statusCode()));
                    continue;
                }
                if (result.body() == null || result.body().isBlank()) {
                    attempts.add(new MirrorAttempt(mirror, false, "Empty response"));
                    continue;
                }
                if (result.looksLikeHtml()) {
                    attempts.add(new MirrorAttempt(mirror, false, "Received HTML error/maintenance page"));
                    continue;
                }
                if (bodyValidator != null && !bodyValidator.test(result.body())) {
                    attempts.add(new MirrorAttempt(mirror, false, "Unexpected response format"));
                    continue;
                }
                attempts.add(new MirrorAttempt(mirror, true, "OK"));
                return new MirrorResponse(mirror, result.body(), Collections.unmodifiableList(attempts));
            } catch (IOException ioe) {
                String msg = ioe.getMessage() != null && !ioe.getMessage().isBlank()
                        ? ioe.getMessage()
                        : ioe.getClass().getSimpleName();
                attempts.add(new MirrorAttempt(mirror, false, msg));
            } catch (Exception e) {
                String msg = e.getMessage() != null && !e.getMessage().isBlank()
                        ? e.getMessage()
                        : e.getClass().getSimpleName();
                attempts.add(new MirrorAttempt(mirror, false, msg));
            }
        }
        return new MirrorResponse(null, null, Collections.unmodifiableList(attempts));
    }

    private static HttpResult fetchWithJdkClient(
            URI uri,
            String postFormBody,
            Duration connectTimeout,
            Duration readTimeout
    ) throws IOException {
        HttpClient.Builder clientBuilder = HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NORMAL);

        try {
            if (Prefs.get("coords.useProxy", false)) {
                String proxyAddress = Prefs.get("coords.proxyAddress", "proxyserver.mydomain.com");
                int proxyPort = (int) Prefs.get("coords.proxyPort", 8080);
                if (proxyAddress != null && !proxyAddress.isBlank() && proxyPort >= 0 && proxyPort <= 65535) {
                    clientBuilder.proxy(ProxySelector.of(new InetSocketAddress(proxyAddress, proxyPort)));
                }
            }
        } catch (Throwable ignored) {
            // Allow running cleanly outside initialized ImageJ Prefs (e.g. unit tests)
        }

        HttpClient client = clientBuilder.build();
        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(uri)
                .timeout(readTimeout)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "text/plain, text/tab-separated-values, */*;q=0.5");

        if (postFormBody != null) {
            reqBuilder.header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                    .POST(HttpRequest.BodyPublishers.ofString(postFormBody, StandardCharsets.UTF_8));
        } else {
            reqBuilder.GET();
        }

        try {
            HttpResponse<String> response = client.send(
                    reqBuilder.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)
            );
            String contentType = response.headers().firstValue("Content-Type").orElse("");
            return new HttpResult(response.statusCode(), contentType, response.body());
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IOException("Request interrupted", ie);
        }
    }
}
