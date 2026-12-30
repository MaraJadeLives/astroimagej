package astroj.catalog;

import astroj.catalog.CatalogHttpClient.HttpFetcher;
import astroj.catalog.CatalogHttpClient.HttpResult;
import astroj.catalog.VariabilityChecker.CatalogSource;
import astroj.catalog.VariabilityChecker.QueryState;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

class VariabilityCheckerTest {
    private static final String SAMPLE_VSX_TSV = """
            #   VizieR Astronomical Server vizier.cfa.harvard.edu
            #RESOURCE=yCat_102027
            _RAJ2000\t_DEJ2000\tName\tType\tmax\tmin\tPeriod
            deg\tdeg\t \t \tmag\tmag\td
            -----------\t-----------\t------------------------------\t------------------------------\t-------\t-------\t-------------------
             97.4447174\t 29.5650501\tGaia DR3 3435189476990283776  \tDSCT|GDOR|SXPHE               \t 13.120\t 13.170\t
             97.4514236\t 29.6373291\tHD 258049                     \tELL                           \t 10.520\t  0.043\t     3.941250000000
            """;

    private static final String SAMPLE_GAIA_TSV = """
            #   VizieR Astronomical Server vizier.cfa.harvard.edu
            #RESOURCE=yCat_1355
            _RAJ2000\t_DEJ2000\tSource\tGmag\tVarFlag
            deg\tdeg\t \tmag\t
            -----------------\t-----------------\t-------------------\t---------\t-------------
            097.5036082376094\t+29.5297290542414\t3435186212815484928\t14.577048\tVARIABLE
            097.8076581220857\t+29.5054454197415\t3435265270275490176\t14.967464\tVARIABLE
            """;

    private static final String SAMPLE_SIMBAD_TAP_TSV = """
            main_id\tra\tdec\totype\tsub_otype
            "V* TestVar"\t97.700000\t29.700000\t"EB*"\t"*"
            "V* TestVar"\t97.700000\t29.700000\t"EB*"\t"V*"
            "Stable Star"\t97.800000\t29.800000\t"*"\t"PM*"
            """;

    private static final String EMPTY_VIZIER_TSV = """
            #   VizieR Astronomical Server vizier.cfa.harvard.edu
            #RESOURCE=yCat_102027
            # No records found
            """;

    @Test
    void classifiesSimbadVariableObjectTypes() {
        assertTrue(VariabilityChecker.isSimbadVariableType("V*"));
        assertTrue(VariabilityChecker.isSimbadVariableType("EB*"));
        assertTrue(VariabilityChecker.isSimbadVariableType("EclBin"));
        assertTrue(VariabilityChecker.isSimbadVariableType("RRLyr"));
        assertTrue(VariabilityChecker.isSimbadVariableType("delSct"));
        assertTrue(VariabilityChecker.isSimbadVariableType("BY*"));
        assertTrue(VariabilityChecker.isSimbadVariableType("QSO"));
        assertTrue(VariabilityChecker.isSimbadVariableType("*|V*"));

        assertFalse(VariabilityChecker.isSimbadVariableType("*"));
        assertFalse(VariabilityChecker.isSimbadVariableType("PM*"));
        assertFalse(VariabilityChecker.isSimbadVariableType("HighPM*"));
        assertFalse(VariabilityChecker.isSimbadVariableType(""));
    }

    @Test
    void parsesVsxGaiaAndSimbadTsvFormats() {
        var vsx = VariabilityChecker.parseVsxTsv(SAMPLE_VSX_TSV);
        assertEquals(2, vsx.size());
        assertEquals("HD 258049", vsx.get(1).name());
        assertEquals("ELL", vsx.get(1).varType());
        assertTrue(vsx.get(1).details().contains("3.94125"));

        var gaia = VariabilityChecker.parseGaiaDr3Tsv(SAMPLE_GAIA_TSV);
        assertEquals(2, gaia.size());
        assertEquals("Gaia DR3 3435186212815484928", gaia.get(0).name());
        assertEquals("VARIABLE", gaia.get(0).varType());

        var simbad = VariabilityChecker.parseSimbadTapTsv(SAMPLE_SIMBAD_TAP_TSV);
        assertEquals(1, simbad.size());
        assertEquals("V* TestVar", simbad.get(0).name());
        assertTrue(simbad.get(0).varType().contains("EB*"));
        assertTrue(simbad.get(0).varType().contains("V*"));
    }

    @Test
    void handlesPartialOutageAndMirrorFallback() {
        HttpFetcher fetcher = (uri, body, ct, rt) -> {
            if (uri.getHost().startsWith("simbad.")) {
                throw new IOException("SIMBAD unreachable");
            }
            if ("vizier.cds.unistra.fr".equals(uri.getHost())) {
                return new HttpResult(404, "text/html", "<!doctype html><html><title>Page unavailable</title></html>");
            }
            if ("vizier.cfa.harvard.edu".equals(uri.getHost())) {
                String q = uri.getQuery() == null ? "" : uri.getQuery();
                if (q.contains("B/vsx/vsx")) {
                    return new HttpResult(200, "text/plain", SAMPLE_VSX_TSV);
                }
                if (q.contains("I/355/gaiadr3")) {
                    return new HttpResult(200, "text/plain", SAMPLE_GAIA_TSV);
                }
            }
            return new HttpResult(503, "text/plain", "down");
        };

        var opts = new VariabilityChecker.Options(true, true, true, 5.0, false);
        var catalog = VariabilityChecker.queryField(97.63665, 29.67230, 15.0, opts,
                fetcher, Duration.ofSeconds(1), Duration.ofSeconds(1));

        assertTrue(catalog.hasAnyFailure());
        assertTrue(catalog.hasAnySuccess());
        assertEquals(1, catalog.failedCatalogs().size());
        assertEquals(CatalogSource.SIMBAD, catalog.failedCatalogs().get(0));
        assertEquals(4, catalog.sources().size());

        // Matches HD 258049 within 1 arcsec
        var match = catalog.findClosestMatch(97.45145, 29.63735, 5.0);
        assertNotNull(match);
        assertEquals("HD 258049", match.source().name());
        assertEquals(CatalogSource.VSX, match.source().catalog());

        // Clean star far from any known variable
        assertNull(catalog.findClosestMatch(97.60000, 29.70000, 5.0));
    }

    @Test
    void fallsBackToSouthAfricanVizierMirror() {
        HttpFetcher fetcher = (uri, body, ct, rt) -> {
            if ("vizier.idia.ac.za".equals(uri.getHost())) {
                return new HttpResult(200, "text/plain", SAMPLE_VSX_TSV);
            }
            return new HttpResult(503, "text/plain", "unavailable");
        };

        var opts = new VariabilityChecker.Options(false, true, false, 5.0, true);
        var catalog = VariabilityChecker.queryField(97.63665, 29.67230, 15.0, opts,
                fetcher, Duration.ofSeconds(1), Duration.ofSeconds(1));
        assertFalse(catalog.hasAnyFailure());
        assertEquals(QueryState.OK, catalog.statuses().get(1).state());
        assertTrue(catalog.statuses().get(1).mirror().contains("vizier.idia.ac.za"));
        assertEquals(2, catalog.sources().size());
    }

    @Test
    void treatsEmptyVizierResponseAsSuccessWithZeroVars() {
        HttpFetcher fetcher = (uri, body, ct, rt) -> {
            if (uri.getHost().equals("vizier.cfa.harvard.edu")) {
                return new HttpResult(200, "text/plain", EMPTY_VIZIER_TSV);
            }
            return new HttpResult(404, "text/plain", "");
        };

        var opts = new VariabilityChecker.Options(false, true, false, 5.0, true);
        var catalog = VariabilityChecker.queryField(97.6, 29.6, 5.0, opts,
                fetcher, Duration.ofSeconds(1), Duration.ofSeconds(1));
        assertFalse(catalog.hasAnyFailure());
        assertEquals(QueryState.OK, catalog.statuses().get(1).state());
        assertEquals(0, catalog.sources().size());
    }
}
