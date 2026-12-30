package astroj.catalog;

import astroj.catalog.CatalogHttpClient.HttpFetcher;
import astroj.catalog.CatalogHttpClient.HttpResult;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TargetResolverTest {
    private static final String SAMPLE_SIMBAD_WASP12 = """
            Object WASP-12 --- OID=1234567 --- Types: *
            Coordinates(ICRS,ep=J2000,eq=2000): 06 30 32.796 +29 40 20.26 (Opt )
            Proper motions: -1.580 -6.958 [0.02 0.02 0]
            """;

    private static final String SAMPLE_SESAME = """
            #=S=Simbad: 1 object found
            %I.0 WASP-12
            %J 97.63665 +29.67229 = 06 30 32.796 +29 40 20.26
            %P -1.58 -6.96
            %C.0 *
            """;

    private static final String SAMPLE_EXOPLANET_ARCHIVE = """
            pl_name\thostname\tra\tdec\tsy_pmra\tsy_pmdec
            WASP-12 b\tWASP-12\t97.6366450\t29.6722662\t-1.5798900\t-6.9577300
            """;

    private static final String HTML_UNAVAILABLE = """
            <!doctype html>
            <html lang="en"><head><title>Page unavailable — CDS</title></head><body>Down</body></html>
            """;

    @Test
    void fallsBackToSecondSimbadMirrorOnTimeoutAndHtmlError() {
        List<String> calledHosts = new ArrayList<>();
        HttpFetcher fetcher = (uri, body, ct, rt) -> {
            calledHosts.add(uri.getHost());
            if ("simbad.cfa.harvard.edu".equals(uri.getHost())) {
                throw new IOException("Read timed out");
            }
            if ("simbad.cds.unistra.fr".equals(uri.getHost())) {
                return new HttpResult(200, "text/html", HTML_UNAVAILABLE);
            }
            if ("simbad.idia.ac.za".equals(uri.getHost())) {
                return new HttpResult(200, "text/plain",
                        "Object WASP-12  ---  *  ---  OID=@4700112   (@@-1,255)  ---  coobox=5273\n"
                                + "Coordinates(ICRS,ep=J2000,eq=2000): 06 30 32.796 +29 40 20.26 (Opt )\n"
                                + "Proper motions: -1.580 -6.958 [0.02 0.02 0]\n");
            }
            return new HttpResult(404, "text/plain", "");
        };

        var result = TargetResolver.resolve("WASP-12", true, fetcher, Duration.ofSeconds(1), Duration.ofSeconds(1));
        assertTrue(result.isResolved());
        assertEquals("SIMBAD", result.target().sourceService());
        assertTrue(result.target().sourceMirror().contains("simbad.idia.ac.za"));
        assertEquals(List.of("simbad.cfa.harvard.edu", "simbad.cds.unistra.fr", "simbad.idia.ac.za"), calledHosts);
        assertEquals("WASP-12", result.target().resolvedName());
        assertEquals("*", result.target().objectType());
        assertEquals(97.63665, result.target().raDeg(), 1e-4);
        assertEquals(29.672294, result.target().decDeg(), 1e-4);
        assertTrue(result.target().hasProperMotion());
        assertEquals(-1.580, result.target().pmRaMasYr(), 1e-3);
        assertEquals(-6.958, result.target().pmDecMasYr(), 1e-3);
        assertFalse(result.target().usedHostFallback());
    }

    @Test
    void fallsBackToSesameWhenAllSimbadMirrorsFail() {
        HttpFetcher fetcher = (uri, body, ct, rt) -> {
            if (uri.getHost().startsWith("simbad.")) {
                return new HttpResult(503, "text/plain", "Service unavailable");
            }
            if (uri.getPath().contains("nph-sesame")) {
                return new HttpResult(200, "text/plain", SAMPLE_SESAME);
            }
            return new HttpResult(404, "text/plain", "");
        };

        var result = TargetResolver.resolve("WASP-12", true, fetcher, Duration.ofSeconds(1), Duration.ofSeconds(1));
        assertTrue(result.isResolved());
        assertEquals("Sesame", result.target().sourceService());
        assertEquals("WASP-12", result.target().resolvedName());
        assertEquals(97.63665, result.target().raDeg(), 1e-5);
        assertEquals(29.67229, result.target().decDeg(), 1e-5);
    }

    @Test
    void fallsBackToExoplanetArchiveWhenSimbadAndSesameFail() {
        HttpFetcher fetcher = (uri, body, ct, rt) -> {
            if (uri.getHost().contains("exoplanetarchive.ipac.caltech.edu")) {
                return new HttpResult(200, "text/tab-separated-values", SAMPLE_EXOPLANET_ARCHIVE);
            }
            throw new IOException("Connection refused");
        };

        var result = TargetResolver.resolve("WASP-12 b", true, fetcher, Duration.ofSeconds(1), Duration.ofSeconds(1));
        assertTrue(result.isResolved());
        assertEquals("NASA Exoplanet Archive", result.target().sourceService());
        assertEquals(97.636645, result.target().raDeg(), 1e-6);
        assertEquals(29.6722662, result.target().decDeg(), 1e-6);
        assertTrue(result.target().hasProperMotion());
        assertEquals(-1.57989, result.target().pmRaMasYr(), 1e-5);
    }

    @Test
    void retriesHostStarWhenPlanetDesignationNotFound() {
        HttpFetcher fetcher = (uri, body, ct, rt) -> {
            String query = uri.getQuery() == null ? "" : uri.getQuery();
            if (uri.getHost().equals("simbad.cfa.harvard.edu")) {
                if (query.contains("TOI-1234+b")) {
                    return new HttpResult(200, "text/plain", "!! Identifier not found in the database : TOI-1234 b\n");
                }
                if (query.contains("TOI-1234")) {
                    return new HttpResult(200, "text/plain", SAMPLE_SIMBAD_WASP12.replace("WASP-12", "TOI-1234"));
                }
            }
            return new HttpResult(404, "text/plain", "");
        };

        var result = TargetResolver.resolve("TOI-1234 b", true, fetcher, Duration.ofSeconds(1), Duration.ofSeconds(1));
        assertTrue(result.isResolved());
        assertTrue(result.target().usedHostFallback());
        assertEquals("TOI-1234 b", result.target().queriedName());
        assertEquals("TOI-1234", result.target().resolvedName());
    }

    @Test
    void rejectsMultipleObjectSyntax() {
        var result = TargetResolver.resolve("M31; M32", true, (u, b, c, r) -> {
            fail("Network should not be called for invalid multi-object syntax");
            return null;
        }, Duration.ofSeconds(1), Duration.ofSeconds(1));
        assertEquals(TargetResolver.Status.MULTIPLE_MATCHES, result.status());
    }

    @Test
    void stripsTrailingPlanetLetterSafely() {
        assertEquals("WASP-12", TargetResolver.stripTrailingPlanetLetter("WASP-12 b"));
        assertEquals("TOI-1234", TargetResolver.stripTrailingPlanetLetter("TOI-1234b"));
        assertEquals("HAT-P-11", TargetResolver.stripTrailingPlanetLetter("HAT-P-11 c"));
        assertNull(TargetResolver.stripTrailingPlanetLetter("Vega"));
        assertNull(TargetResolver.stripTrailingPlanetLetter("HD 189733"));
    }

    @Test
    void computesSphericalSeparationAcrossRaWrap() {
        double sepWrap = TargetResolver.angularSeparationArcsec(359.999, 0.0, 0.001, 0.0);
        assertEquals(7.2, sepWrap, 0.05);

        double sepPole = TargetResolver.angularSeparationArcsec(0.0, 89.99, 180.0, 89.99);
        assertEquals(72.0, sepPole, 0.1);
    }

    @Test
    void coneSearchFallsBackAcrossMirrors() {
        HttpFetcher fetcher = (uri, body, ct, rt) -> {
            if ("simbad.cds.unistra.fr".equals(uri.getHost())) {
                return new HttpResult(404, "text/html", HTML_UNAVAILABLE);
            }
            if ("simbad.cfa.harvard.edu".equals(uri.getHost())) {
                return new HttpResult(200, "text/plain", "Number of objects : 1\n\n\n\n1 | 0.12 | WASP-12 | *\n");
            }
            return new HttpResult(500, "text/plain", "");
        };

        var res = TargetResolver.queryCone("06:30:32+29:40:20", 15, "arcsec", "ASCII",
                false, fetcher, Duration.ofSeconds(1), Duration.ofSeconds(1));
        assertTrue(res.success());
        assertTrue(res.mirror().contains("simbad.cfa.harvard.edu"));
        assertTrue(res.body().contains("WASP-12"));
    }
}
