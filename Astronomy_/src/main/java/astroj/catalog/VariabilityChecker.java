package astroj.catalog;

import astroj.catalog.CatalogHttpClient.HttpFetcher;
import astroj.catalog.CatalogHttpClient.MirrorAttempt;
import astroj.catalog.CatalogHttpClient.MirrorResponse;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Screens candidate comparison and check stars for known variability by performing
 * single-shot field-of-view cone searches across:
 * <ul>
 *   <li>SIMBAD ({@code sim-tap/sync}) variable, eclipsing, pulsating, eruptive, rotating, cataclysmic, and AGN types</li>
 *   <li>AAVSO International Variable Star Index (VSX, VizieR {@code B/vsx/vsx})</li>
 *   <li>Gaia DR3 variability flag (VizieR {@code I/355/gaiadr3}, {@code VarFlag=VARIABLE})</li>
 * </ul>
 * Every catalog query uses automatic mirror fallback via {@link CatalogHttpClient}.
 */
public final class VariabilityChecker {
    public static final double DEFAULT_MATCH_RADIUS_ARCSEC = 5.0;

    /**
     * Legacy and modern SIMBAD object-type codes that indicate photometric variability
     * or suitability risk for comparison/check stars.
     */
    private static final Set<String> SIMBAD_VARIABLE_CODES;
    private static final Set<String> SIMBAD_VARIABLE_CODES_LOWER;

    static {
        Set<String> codes = new LinkedHashSet<>(List.of(
                // General & pulsating variables
                "V*", "V*?", "Var", "Variable*", "Ir*", "IrregV*", "Pu*", "PulsV*",
                "LP*", "LP*?", "LPV*", "Mi*", "Mira", "SR*", "SemiRegV*", "WV*", "Type2Cep",
                "Ce*", "cC*", "Cep", "Cepheid", "deltaCep", "RR*", "RRLyr", "dS*", "delSct",
                "gD*", "gammaDor", "bC*", "betaCep", "SX*", "SXPhe", "RC*", "RCrB", "RV*",
                "RVTau", "a2*", "alpha2CVn", "OptVar", "longP",
                // Eclipsing / ellipsoidal / rotating binaries & spotted stars
                "EB*", "EB*?", "EclBin", "EclBin?", "El*", "EllipVar", "BY*", "BYDra",
                "RS*", "RSCVn", "Ro*", "RotV*", "Al*", "bL*", "WU*",
                // Eruptive / flare / pre-main-sequence / emission / supergiant
                "Er*", "Eruptive*", "Fl*", "Flare*", "FU*", "FUOr", "Or*", "OriV*",
                "TT*", "TTau*", "Y*O", "Y*?", "YSO", "Ae*", "Be*", "Pe*", "Em*",
                "WR*", "S*", "C*", "SG*", "OH*",
                // Cataclysmic / novae / supernovae / X-ray binaries
                "CV*", "CV*?", "CataclyV*", "DN*", "DwarfNova", "DQ*", "AM*", "NL*",
                "No*", "Nova", "SN*", "SN", "XB*", "XrayBin", "LXB", "HXB", "LX*", "HX*",
                // Extragalactic variables
                "QSO", "AGN", "BLL", "BLLac", "Bla", "Blazar", "Sy1", "Sy2", "SyG",
                "Seyfert_1", "Seyfert_2"
        ));
        SIMBAD_VARIABLE_CODES = Collections.unmodifiableSet(codes);
        Set<String> lower = new LinkedHashSet<>();
        for (String c : codes) {
            lower.add(c.toLowerCase(Locale.ROOT));
        }
        SIMBAD_VARIABLE_CODES_LOWER = Collections.unmodifiableSet(lower);
    }

    private VariabilityChecker() {
    }

    public enum CatalogSource {
        SIMBAD("SIMBAD"),
        VSX("AAVSO VSX"),
        GAIA_DR3("Gaia DR3");

        private final String displayName;

        CatalogSource(String displayName) {
            this.displayName = displayName;
        }

        public String displayName() {
            return displayName;
        }
    }

    public enum QueryState {
        OK,
        FAILED,
        SKIPPED
    }

    public record Options(
            boolean checkSimbad,
            boolean checkVsx,
            boolean checkGaiaDr3,
            double matchRadiusArcsec,
            boolean preferHarvard
    ) {
        public static Options defaults() {
            return new Options(
                    true,
                    true,
                    true,
                    DEFAULT_MATCH_RADIUS_ARCSEC,
                    CatalogHttpClient.readUseHarvardPreference(true)
            );
        }

        public Options {
            if (!Double.isFinite(matchRadiusArcsec) || matchRadiusArcsec <= 0.0) {
                matchRadiusArcsec = DEFAULT_MATCH_RADIUS_ARCSEC;
            }
        }
    }

    public record VariableSource(
            CatalogSource catalog,
            String name,
            double raDeg,
            double decDeg,
            String varType,
            String details
    ) {
    }

    public record VariableMatch(VariableSource source, double separationArcsec) {
        public String shortDescription() {
            StringBuilder sb = new StringBuilder();
            sb.append(source.catalog().displayName()).append(": ");
            if (source.varType() != null && !source.varType().isBlank()) {
                sb.append(source.varType());
            } else {
                sb.append("VARIABLE");
            }
            if (source.name() != null && !source.name().isBlank()) {
                sb.append(" (").append(source.name()).append(")");
            }
            sb.append(String.format(Locale.ROOT, " @ %.2f\"", separationArcsec));
            return sb.toString();
        }
    }

    public record CatalogQueryStatus(
            CatalogSource catalog,
            QueryState state,
            String mirror,
            int recordCount,
            String message,
            List<MirrorAttempt> attempts
    ) {
        public String shortStatus() {
            return switch (state) {
                case OK -> catalog.displayName() + " (" + CatalogHttpClient.hostOf(mirror) + "): " + recordCount + " vars";
                case FAILED -> catalog.displayName() + ": FAILED";
                case SKIPPED -> catalog.displayName() + ": skipped";
            };
        }
    }

    public record FieldCatalog(
            double centerRaDeg,
            double centerDecDeg,
            double radiusArcmin,
            List<VariableSource> sources,
            List<CatalogQueryStatus> statuses
    ) {
        public boolean hasAnyFailure() {
            for (CatalogQueryStatus status : statuses) {
                if (status.state() == QueryState.FAILED) {
                    return true;
                }
            }
            return false;
        }

        public boolean hasAnySuccess() {
            for (CatalogQueryStatus status : statuses) {
                if (status.state() == QueryState.OK) {
                    return true;
                }
            }
            return false;
        }

        public List<CatalogSource> failedCatalogs() {
            List<CatalogSource> failed = new ArrayList<>();
            for (CatalogQueryStatus status : statuses) {
                if (status.state() == QueryState.FAILED) {
                    failed.add(status.catalog());
                }
            }
            return failed;
        }

        public String statusSummary() {
            StringBuilder sb = new StringBuilder();
            for (CatalogQueryStatus status : statuses) {
                if (!sb.isEmpty()) {
                    sb.append(" | ");
                }
                sb.append(status.shortStatus());
            }
            return sb.toString();
        }

        public List<VariableMatch> findMatches(double raDeg, double decDeg, double matchRadiusArcsec) {
            List<VariableMatch> matches = new ArrayList<>();
            for (VariableSource src : sources) {
                double sep = TargetResolver.angularSeparationArcsec(raDeg, decDeg, src.raDeg(), src.decDeg());
                if (sep <= matchRadiusArcsec) {
                    matches.add(new VariableMatch(src, sep));
                }
            }
            matches.sort(Comparator.comparingDouble(VariableMatch::separationArcsec));
            return matches;
        }

        public VariableMatch findClosestMatch(double raDeg, double decDeg, double matchRadiusArcsec) {
            VariableMatch best = null;
            for (VariableSource src : sources) {
                double sep = TargetResolver.angularSeparationArcsec(raDeg, decDeg, src.raDeg(), src.decDeg());
                if (sep <= matchRadiusArcsec && (best == null || sep < best.separationArcsec())) {
                    best = new VariableMatch(src, sep);
                }
            }
            return best;
        }
    }

    /**
     * Queries all enabled variability catalogs for the specified field of view.
     */
    public static FieldCatalog queryField(double centerRaDeg, double centerDecDeg, double radiusArcmin, Options options) {
        return queryField(
                centerRaDeg,
                centerDecDeg,
                radiusArcmin,
                options,
                CatalogHttpClient.defaultFetcher(),
                CatalogHttpClient.DEFAULT_CONNECT_TIMEOUT,
                CatalogHttpClient.DEFAULT_READ_TIMEOUT
        );
    }

    public static FieldCatalog queryField(
            double centerRaDeg,
            double centerDecDeg,
            double radiusArcmin,
            Options options,
            HttpFetcher fetcher,
            Duration connectTimeout,
            Duration readTimeout
    ) {
        Options opts = options != null ? options : Options.defaults();
        double safeRa = TargetResolver.normalizeRaDeg(centerRaDeg);
        double safeDec = TargetResolver.clampDecDeg(centerDecDeg);
        double safeRadiusArcmin = Math.max(0.5, Math.min(180.0, radiusArcmin));

        List<VariableSource> allSources = new ArrayList<>();
        List<CatalogQueryStatus> statuses = new ArrayList<>();

        if (opts.checkSimbad()) {
            CatalogOutcome outcome = querySimbadVariables(safeRa, safeDec, safeRadiusArcmin, opts.preferHarvard(), fetcher, connectTimeout, readTimeout);
            allSources.addAll(outcome.sources());
            statuses.add(outcome.status());
        } else {
            statuses.add(new CatalogQueryStatus(CatalogSource.SIMBAD, QueryState.SKIPPED, null, 0, "Disabled", List.of()));
        }

        if (opts.checkVsx()) {
            CatalogOutcome outcome = queryVsxVariables(safeRa, safeDec, safeRadiusArcmin, opts.preferHarvard(), fetcher, connectTimeout, readTimeout);
            allSources.addAll(outcome.sources());
            statuses.add(outcome.status());
        } else {
            statuses.add(new CatalogQueryStatus(CatalogSource.VSX, QueryState.SKIPPED, null, 0, "Disabled", List.of()));
        }

        if (opts.checkGaiaDr3()) {
            CatalogOutcome outcome = queryGaiaDr3Variables(safeRa, safeDec, safeRadiusArcmin, opts.preferHarvard(), fetcher, connectTimeout, readTimeout);
            allSources.addAll(outcome.sources());
            statuses.add(outcome.status());
        } else {
            statuses.add(new CatalogQueryStatus(CatalogSource.GAIA_DR3, QueryState.SKIPPED, null, 0, "Disabled", List.of()));
        }

        return new FieldCatalog(
                safeRa,
                safeDec,
                safeRadiusArcmin,
                Collections.unmodifiableList(allSources),
                Collections.unmodifiableList(statuses)
        );
    }

    private record CatalogOutcome(List<VariableSource> sources, CatalogQueryStatus status) {
    }

    private static CatalogOutcome querySimbadVariables(
            double raDeg,
            double decDeg,
            double radiusArcmin,
            boolean preferHarvard,
            HttpFetcher fetcher,
            Duration connectTimeout,
            Duration readTimeout
    ) {
        double radiusDeg = radiusArcmin / 60.0;
        String adql = buildSimbadVariableAdql(raDeg, decDeg, radiusDeg);
        String formBody = "REQUEST=doQuery&LANG=ADQL&FORMAT=tsv&QUERY="
                + URLEncoder.encode(adql, StandardCharsets.UTF_8);

        MirrorResponse resp = CatalogHttpClient.executeWithFallback(
                CatalogHttpClient.getSimbadMirrors(preferHarvard),
                mirror -> mirror + "sim-tap/sync",
                formBody,
                body -> body.contains("main_id") || body.contains("otype") || body.contains("\t"),
                fetcher,
                connectTimeout,
                readTimeout
        );
        if (!resp.isSuccess()) {
            return new CatalogOutcome(
                    List.of(),
                    new CatalogQueryStatus(CatalogSource.SIMBAD, QueryState.FAILED, null, 0, resp.summaryOfFailures(), resp.attempts())
            );
        }
        List<VariableSource> sources = parseSimbadTapTsv(resp.body());
        return new CatalogOutcome(
                sources,
                new CatalogQueryStatus(CatalogSource.SIMBAD, QueryState.OK, resp.mirror(), sources.size(), "OK", resp.attempts())
        );
    }

    private static CatalogOutcome queryVsxVariables(
            double raDeg,
            double decDeg,
            double radiusArcmin,
            boolean preferHarvard,
            HttpFetcher fetcher,
            Duration connectTimeout,
            Duration readTimeout
    ) {
        String center = formatVizierCoord(raDeg, decDeg);
        String querySuffix = "asu-tsv?-source=B/vsx/vsx"
                + "&-c=" + URLEncoder.encode(center, StandardCharsets.UTF_8)
                + "&-c.rm=" + String.format(Locale.ROOT, "%.3f", radiusArcmin)
                + "&-out.max=5000"
                + "&-out=_RAJ2000,_DEJ2000,Name,Type,max,min,Period";

        MirrorResponse resp = CatalogHttpClient.fetchWithFallback(
                CatalogHttpClient.getVizierMirrors(preferHarvard),
                mirror -> mirror + querySuffix,
                VariabilityChecker::looksLikeVizierTsv,
                fetcher,
                connectTimeout,
                readTimeout
        );
        if (!resp.isSuccess()) {
            return new CatalogOutcome(
                    List.of(),
                    new CatalogQueryStatus(CatalogSource.VSX, QueryState.FAILED, null, 0, resp.summaryOfFailures(), resp.attempts())
            );
        }
        List<VariableSource> sources = parseVsxTsv(resp.body());
        return new CatalogOutcome(
                sources,
                new CatalogQueryStatus(CatalogSource.VSX, QueryState.OK, resp.mirror(), sources.size(), "OK", resp.attempts())
        );
    }

    private static CatalogOutcome queryGaiaDr3Variables(
            double raDeg,
            double decDeg,
            double radiusArcmin,
            boolean preferHarvard,
            HttpFetcher fetcher,
            Duration connectTimeout,
            Duration readTimeout
    ) {
        String center = formatVizierCoord(raDeg, decDeg);
        String querySuffix = "asu-tsv?-source=I/355/gaiadr3"
                + "&-c=" + URLEncoder.encode(center, StandardCharsets.UTF_8)
                + "&-c.rm=" + String.format(Locale.ROOT, "%.3f", radiusArcmin)
                + "&VarFlag=VARIABLE"
                + "&-out.max=10000"
                + "&-out=_RAJ2000,_DEJ2000,Source,Gmag,VarFlag";

        MirrorResponse resp = CatalogHttpClient.fetchWithFallback(
                CatalogHttpClient.getVizierMirrors(preferHarvard),
                mirror -> mirror + querySuffix,
                VariabilityChecker::looksLikeVizierTsv,
                fetcher,
                connectTimeout,
                readTimeout
        );
        if (!resp.isSuccess()) {
            return new CatalogOutcome(
                    List.of(),
                    new CatalogQueryStatus(CatalogSource.GAIA_DR3, QueryState.FAILED, null, 0, resp.summaryOfFailures(), resp.attempts())
            );
        }
        List<VariableSource> sources = parseGaiaDr3Tsv(resp.body());
        return new CatalogOutcome(
                sources,
                new CatalogQueryStatus(CatalogSource.GAIA_DR3, QueryState.OK, resp.mirror(), sources.size(), "OK", resp.attempts())
        );
    }

    static String buildSimbadVariableAdql(double raDeg, double decDeg, double radiusDeg) {
        StringBuilder inList = new StringBuilder();
        for (String code : SIMBAD_VARIABLE_CODES) {
            if (!inList.isEmpty()) {
                inList.append(',');
            }
            inList.append('\'').append(code.replace("'", "''")).append('\'');
        }
        return String.format(
                Locale.ROOT,
                "SELECT b.main_id, b.ra, b.dec, b.otype, o.otype AS sub_otype "
                        + "FROM basic AS b "
                        + "LEFT OUTER JOIN otypes AS o ON b.oid = o.oidref "
                        + "WHERE CONTAINS(POINT('ICRS', b.ra, b.dec), CIRCLE('ICRS', %.6f, %.6f, %.6f)) = 1 "
                        + "AND b.ra IS NOT NULL AND b.dec IS NOT NULL "
                        + "AND (b.otype IN (%s) OR o.otype IN (%s))",
                raDeg, decDeg, radiusDeg, inList, inList
        );
    }

    static List<VariableSource> parseSimbadTapTsv(String tsv) {
        if (tsv == null || tsv.isBlank()) {
            return List.of();
        }
        String[] lines = tsv.split("\\R");
        int headerIdx = -1;
        for (int i = 0; i < lines.length; i++) {
            String trimmed = lines[i].trim();
            if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
                headerIdx = i;
                break;
            }
        }
        if (headerIdx < 0) {
            return List.of();
        }

        String[] headers = splitTsvLine(lines[headerIdx]);
        int idIdx = findColumn(headers, "main_id");
        int raIdx = findColumn(headers, "ra");
        int decIdx = findColumn(headers, "dec");
        int otypeIdx = findColumn(headers, "otype");
        int subIdx = findColumn(headers, "sub_otype");
        if (raIdx < 0 || decIdx < 0) {
            return List.of();
        }

        // Deduplicate rows caused by joining basic -> otypes
        Map<String, VariableSource> byId = new LinkedHashMap<>();
        for (int i = headerIdx + 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isBlank() || line.trim().startsWith("#")) {
                continue;
            }
            String[] cols = splitTsvLine(line);
            if (cols.length <= Math.max(raIdx, decIdx)) {
                continue;
            }
            double ra = parseDoubleOrNaN(cols[raIdx]);
            double dec = parseDoubleOrNaN(cols[decIdx]);
            if (!Double.isFinite(ra) || !Double.isFinite(dec)) {
                continue;
            }
            String mainId = idIdx >= 0 && idIdx < cols.length ? stripQuotes(cols[idIdx]) : "";
            String otype = otypeIdx >= 0 && otypeIdx < cols.length ? stripQuotes(cols[otypeIdx]) : "";
            String subType = subIdx >= 0 && subIdx < cols.length ? stripQuotes(cols[subIdx]) : "";
            String matchedType = isSimbadVariableType(subType) ? subType
                    : (isSimbadVariableType(otype) ? otype : "");
            if (matchedType.isEmpty()) {
                continue;
            }
            String key = mainId.isEmpty() ? (ra + "," + dec) : mainId;
            VariableSource existing = byId.get(key);
            if (existing == null) {
                String details = !otype.isEmpty() && !otype.equals(matchedType) ? "main type: " + otype : "";
                byId.put(key, new VariableSource(CatalogSource.SIMBAD, mainId, ra, dec, matchedType, details));
            } else if (!existing.varType().contains(matchedType)) {
                byId.put(key, new VariableSource(
                        CatalogSource.SIMBAD,
                        existing.name(),
                        existing.raDeg(),
                        existing.decDeg(),
                        existing.varType() + "|" + matchedType,
                        existing.details()
                ));
            }
        }
        return new ArrayList<>(byId.values());
    }

    static List<VariableSource> parseVsxTsv(String tsv) {
        List<String[]> rows = parseVizierDataRows(tsv);
        if (rows.isEmpty()) {
            return List.of();
        }
        String[] headers = rows.getFirst();
        int raIdx = findColumn(headers, "_RAJ2000");
        int decIdx = findColumn(headers, "_DEJ2000");
        int nameIdx = findColumn(headers, "Name");
        int typeIdx = findColumn(headers, "Type");
        int maxIdx = findColumn(headers, "max");
        int minIdx = findColumn(headers, "min");
        int periodIdx = findColumn(headers, "Period");
        if (raIdx < 0 || decIdx < 0) {
            return List.of();
        }

        List<VariableSource> results = new ArrayList<>();
        for (int i = 1; i < rows.size(); i++) {
            String[] cols = rows.get(i);
            if (cols.length <= Math.max(raIdx, decIdx)) {
                continue;
            }
            double ra = parseDoubleOrNaN(cols[raIdx]);
            double dec = parseDoubleOrNaN(cols[decIdx]);
            if (!Double.isFinite(ra) || !Double.isFinite(dec)) {
                continue;
            }
            String name = colValue(cols, nameIdx);
            String type = colValue(cols, typeIdx);
            if (type.isEmpty()) {
                type = "VAR";
            }
            StringBuilder details = new StringBuilder();
            String maxMag = colValue(cols, maxIdx);
            String minMag = colValue(cols, minIdx);
            String period = colValue(cols, periodIdx);
            if (!maxMag.isEmpty() || !minMag.isEmpty()) {
                details.append("mag ").append(maxMag).append("/").append(minMag);
            }
            if (!period.isEmpty()) {
                if (!details.isEmpty()) {
                    details.append(", ");
                }
                details.append("P=").append(period).append(" d");
            }
            results.add(new VariableSource(CatalogSource.VSX, name, ra, dec, type, details.toString()));
        }
        return results;
    }

    static List<VariableSource> parseGaiaDr3Tsv(String tsv) {
        List<String[]> rows = parseVizierDataRows(tsv);
        if (rows.isEmpty()) {
            return List.of();
        }
        String[] headers = rows.getFirst();
        int raIdx = findColumn(headers, "_RAJ2000");
        int decIdx = findColumn(headers, "_DEJ2000");
        int sourceIdx = findColumn(headers, "Source");
        int gmagIdx = findColumn(headers, "Gmag");
        int flagIdx = findColumn(headers, "VarFlag");
        if (raIdx < 0 || decIdx < 0) {
            return List.of();
        }

        List<VariableSource> results = new ArrayList<>();
        for (int i = 1; i < rows.size(); i++) {
            String[] cols = rows.get(i);
            if (cols.length <= Math.max(raIdx, decIdx)) {
                continue;
            }
            double ra = parseDoubleOrNaN(cols[raIdx]);
            double dec = parseDoubleOrNaN(cols[decIdx]);
            if (!Double.isFinite(ra) || !Double.isFinite(dec)) {
                continue;
            }
            String flag = colValue(cols, flagIdx);
            if (!flag.isEmpty() && !flag.equalsIgnoreCase("VARIABLE")) {
                continue;
            }
            String sourceId = colValue(cols, sourceIdx);
            String name = sourceId.isEmpty() ? "Gaia DR3 source" : "Gaia DR3 " + sourceId;
            String gmag = colValue(cols, gmagIdx);
            String details = gmag.isEmpty() ? "" : "G=" + gmag + " mag";
            results.add(new VariableSource(CatalogSource.GAIA_DR3, name, ra, dec, "VARIABLE", details));
        }
        return results;
    }

    /**
     * Returns {@code true} if the given SIMBAD object type (or pipe-separated list) indicates
     * a known/suspected variable star, eclipsing binary, eruptive/pulsating/rotating star, or AGN/QSO.
     */
    public static boolean isSimbadVariableType(String otype) {
        if (otype == null || otype.isBlank()) {
            return false;
        }
        for (String token : otype.split("[|,\\s]+")) {
            String cleaned = token.trim();
            if (cleaned.isEmpty()) {
                continue;
            }
            String lower = cleaned.toLowerCase(Locale.ROOT);
            if (SIMBAD_VARIABLE_CODES_LOWER.contains(lower)) {
                return true;
            }
            if (lower.startsWith("v*") || lower.startsWith("eb*") || lower.startsWith("rr*")
                    || lower.startsWith("lp*") || lower.startsWith("cv*") || lower.startsWith("sr*")
                    || lower.contains("variable") || lower.contains("eclips") || lower.contains("pulsat")
                    || lower.contains("cepheid") || lower.contains("mira")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Extracts the header row (index 0) and data rows from a VizieR {@code asu-tsv} response,
     * skipping comment lines, the units line, and the dashed separator line.
     */
    static List<String[]> parseVizierDataRows(String tsv) {
        if (tsv == null || tsv.isBlank()) {
            return List.of();
        }
        String[] lines = tsv.split("\\R");
        List<String[]> rows = new ArrayList<>();
        boolean foundHeader = false;
        boolean skippedUnitsOrDash = false;
        for (String rawLine : lines) {
            String trimmed = rawLine.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            if (!foundHeader) {
                rows.add(splitTsvLine(rawLine));
                foundHeader = true;
                continue;
            }
            if (!skippedUnitsOrDash) {
                if (isSeparatorLine(trimmed)) {
                    skippedUnitsOrDash = true;
                    continue;
                }
                // VizieR emits a units line directly before the dashed separator line
                if (rows.size() == 1 && looksLikeUnitsLine(rawLine)) {
                    continue;
                }
                skippedUnitsOrDash = true;
            }
            if (isSeparatorLine(trimmed)) {
                continue;
            }
            rows.add(splitTsvLine(rawLine));
        }
        return rows;
    }

    private static boolean looksLikeVizierTsv(String body) {
        return body.contains("VizieR") || body.contains("_RAJ2000") || body.contains("#RESOURCE=");
    }

    private static boolean isSeparatorLine(String trimmed) {
        return trimmed.startsWith("---") && trimmed.replace("-", "").replace("\t", "").trim().isEmpty();
    }

    private static boolean looksLikeUnitsLine(String rawLine) {
        String lower = rawLine.toLowerCase(Locale.ROOT);
        return lower.contains("deg") && lower.contains("\t");
    }

    private static String formatVizierCoord(double raDeg, double decDeg) {
        return String.format(Locale.ROOT, "%.6f%+.6f", raDeg, decDeg);
    }

    private static String[] splitTsvLine(String line) {
        String[] parts = line.split("\t", -1);
        for (int i = 0; i < parts.length; i++) {
            parts[i] = parts[i].trim();
        }
        return parts;
    }

    private static int findColumn(String[] headers, String name) {
        for (int i = 0; i < headers.length; i++) {
            if (stripQuotes(headers[i]).equalsIgnoreCase(name)) {
                return i;
            }
        }
        return -1;
    }

    private static String colValue(String[] cols, int idx) {
        if (idx < 0 || idx >= cols.length) {
            return "";
        }
        return stripQuotes(cols[idx]).trim();
    }

    private static String stripQuotes(String value) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            return trimmed.substring(1, trimmed.length() - 1).trim();
        }
        return trimmed;
    }

    private static double parseDoubleOrNaN(String s) {
        if (s == null) {
            return Double.NaN;
        }
        String trimmed = stripQuotes(s);
        if (trimmed.isEmpty()) {
            return Double.NaN;
        }
        try {
            return Double.parseDouble(trimmed);
        } catch (NumberFormatException e) {
            return Double.NaN;
        }
    }
}
