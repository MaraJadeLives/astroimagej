package astroj.catalog;

import astroj.catalog.CatalogHttpClient.HttpFetcher;
import astroj.catalog.CatalogHttpClient.MirrorAttempt;
import astroj.catalog.CatalogHttpClient.MirrorResponse;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Resolves astronomical target names (including exoplanets and host stars) to
 * J2000/ICRS coordinates and proper motions using automatic mirror fallback.
 * <p>
 * Resolution chain for each candidate identifier:
 * <ol>
 *   <li>SIMBAD {@code sim-id} ASCII query across all SIMBAD mirrors</li>
 *   <li>Sesame name resolver across CDS / CfA mirrors</li>
 *   <li>NASA Exoplanet Archive TAP ({@code ps} table) for confirmed exoplanets/hosts</li>
 * </ol>
 * If an exoplanet identifier with a trailing planet letter (e.g. {@code WASP-12 b})
 * fails to resolve directly, the resolver automatically retries the host star name
 * (e.g. {@code WASP-12}) and flags {@link TargetInfo#usedHostFallback()}.
 */
public final class TargetResolver {
    private static final Pattern SIMBAD_COORDS_PATTERN = Pattern.compile(
            "Coordinates\\(ICRS[^)]*\\):\\s*([^\\(]+)");
    private static final Pattern SIMBAD_OBJECT_LINE = Pattern.compile(
            "^Object\\s+(.+?)\\s+---", Pattern.MULTILINE);
    private static final Pattern SIMBAD_PM_PATTERN = Pattern.compile(
            "^Proper motions:\\s*([+-]?\\d+(?:\\.\\d+)?)\\s+([+-]?\\d+(?:\\.\\d+)?)", Pattern.MULTILINE);
    private static final Pattern SIMBAD_TYPE_IN_HEADER = Pattern.compile(
            "^Object\\s+.+?\\s+---\\s+OID=\\d+\\s+---\\s+Types:\\s*(.+)$", Pattern.MULTILINE);
    private static final Pattern SIMBAD4_TYPE_IN_HEADER = Pattern.compile(
            "^Object\\s+.+?\\s+---\\s+([^\\s]+(?:\\s+[^-\\s][^\\s]*)*)\\s+---\\s+OID=", Pattern.MULTILINE);
    private static final Pattern SESAME_JPOS_DEG = Pattern.compile(
            "^%J\\s+([+-]?\\d+(?:\\.\\d+)?)\\s+([+-]?\\d+(?:\\.\\d+)?)", Pattern.MULTILINE);
    private static final Pattern SESAME_PM = Pattern.compile(
            "^%P\\s+([+-]?\\d+(?:\\.\\d+)?)\\s+([+-]?\\d+(?:\\.\\d+)?)", Pattern.MULTILINE);
    private static final Pattern SESAME_TYPE = Pattern.compile(
            "^%C\\.0\\s+(.+)$", Pattern.MULTILINE);
    private static final Pattern SESAME_ONAME = Pattern.compile(
            "^%I\\.0\\s+(.+)$", Pattern.MULTILINE);
    private static final Pattern PLANET_LETTER_PATTERN = Pattern.compile(
            "^(.+?)\\s*([b-i])$");
    private static final Pattern NUMBER_PATTERN = Pattern.compile(
            "[+-]?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][+-]?\\d+)?");

    private TargetResolver() {
    }

    public enum Status {
        RESOLVED,
        NOT_FOUND,
        NETWORK_ERROR,
        MULTIPLE_MATCHES,
        INVALID_INPUT
    }

    public record TargetInfo(
            String queriedName,
            String resolvedName,
            double raDeg,
            double decDeg,
            double pmRaMasYr,
            double pmDecMasYr,
            boolean hasProperMotion,
            String objectType,
            String sourceService,
            String sourceMirror,
            boolean usedHostFallback,
            String rawSimbadAscii
    ) {
        public double raHours() {
            return raDeg / 15.0;
        }

        public String raSexagesimal() {
            return formatRaSexagesimal(raDeg, 3);
        }

        public String decSexagesimal() {
            return formatDecSexagesimal(decDeg, 2);
        }

        public String coordsText() {
            return raSexagesimal() + " " + decSexagesimal();
        }
    }

    public record TargetResolutionResult(
            Status status,
            TargetInfo target,
            String message,
            List<MirrorAttempt> attempts
    ) {
        public boolean isResolved() {
            return status == Status.RESOLVED && target != null;
        }
    }

    public record ConeSearchResult(
            boolean success,
            String mirror,
            String body,
            String errorSummary,
            List<MirrorAttempt> attempts
    ) {
    }

    public static TargetResolutionResult resolve(String targetName) {
        return resolve(
                targetName,
                CatalogHttpClient.readUseHarvardPreference(true),
                CatalogHttpClient.defaultFetcher(),
                CatalogHttpClient.DEFAULT_CONNECT_TIMEOUT,
                CatalogHttpClient.DEFAULT_READ_TIMEOUT
        );
    }

    public static TargetResolutionResult resolve(
            String targetName,
            boolean preferHarvard,
            HttpFetcher fetcher,
            Duration connectTimeout,
            Duration readTimeout
    ) {
        if (targetName == null || targetName.trim().isEmpty()) {
            return new TargetResolutionResult(Status.INVALID_INPUT, null, "Target name is empty.", List.of());
        }
        String cleaned = targetName.trim();
        if (cleaned.contains(";")) {
            return new TargetResolutionResult(
                    Status.MULTIPLE_MATCHES,
                    null,
                    "More than one object queried. Avoid ';' in object syntax.",
                    List.of()
            );
        }

        List<MirrorAttempt> allAttempts = new ArrayList<>();
        TargetResolutionResult exact = resolveSingleIdentifier(
                cleaned, cleaned, false, preferHarvard, fetcher, connectTimeout, readTimeout, allAttempts
        );
        if (exact.isResolved() || exact.status() == Status.MULTIPLE_MATCHES) {
            return new TargetResolutionResult(exact.status(), exact.target(), exact.message(), Collections.unmodifiableList(allAttempts));
        }

        String hostCandidate = stripTrailingPlanetLetter(cleaned);
        if (hostCandidate != null && !hostCandidate.equalsIgnoreCase(cleaned)) {
            TargetResolutionResult hostResult = resolveSingleIdentifier(
                    cleaned, hostCandidate, true, preferHarvard, fetcher, connectTimeout, readTimeout, allAttempts
            );
            if (hostResult.isResolved()) {
                return new TargetResolutionResult(
                        Status.RESOLVED,
                        hostResult.target(),
                        "Resolved exoplanet host star '" + hostCandidate + "' via " + hostResult.target().sourceService() + ".",
                        Collections.unmodifiableList(allAttempts)
                );
            }
            // Prefer exact result status if host fallback also fails
            Status combinedStatus = (exact.status() == Status.NOT_FOUND || hostResult.status() == Status.NOT_FOUND)
                    ? Status.NOT_FOUND
                    : Status.NETWORK_ERROR;
            String msg = combinedStatus == Status.NOT_FOUND
                    ? "Could not resolve '" + cleaned + "' (or host '" + hostCandidate + "')."
                    : exact.message();
            return new TargetResolutionResult(combinedStatus, null, msg, Collections.unmodifiableList(allAttempts));
        }

        return new TargetResolutionResult(exact.status(), null, exact.message(), Collections.unmodifiableList(allAttempts));
    }

    private static TargetResolutionResult resolveSingleIdentifier(
            String originalQuery,
            String candidateName,
            boolean isHostFallback,
            boolean preferHarvard,
            HttpFetcher fetcher,
            Duration connectTimeout,
            Duration readTimeout,
            List<MirrorAttempt> allAttempts
    ) {
        boolean anyServerAnswered = false;
        boolean sawMultiple = false;
        String simbadErrorMsg = null;

        // 1. SIMBAD sim-id across mirrors
        String encoded = URLEncoder.encode(candidateName, StandardCharsets.UTF_8);
        List<String> simbadMirrors = CatalogHttpClient.getSimbadMirrors(preferHarvard);
        for (String mirror : simbadMirrors) {
            String url = mirror + "sim-id?Ident=" + encoded + "&output.format=ASCII";
            MirrorResponse resp = CatalogHttpClient.fetchWithFallback(
                    List.of(mirror),
                    m -> url,
                    body -> body.contains("Coordinates(") || body.startsWith("!!") || body.contains("Number of objects") || body.contains("Object "),
                    fetcher,
                    connectTimeout,
                    readTimeout
            );
            allAttempts.addAll(resp.attempts());
            if (!resp.isSuccess()) {
                continue;
            }
            anyServerAnswered = true;
            String body = resp.body().replace("null", "");
            if (body.contains("Number of objects :")) {
                sawMultiple = true;
                simbadErrorMsg = "More than one object queried. Avoid ';' in object syntax.";
                break;
            }
            if (body.trim().startsWith("!!")) {
                String firstLine = firstLine(body).replace("java.lang.Exception:", "").trim();
                simbadErrorMsg = firstLine;
                // Don't retry identical query on other SIMBAD mirrors when SIMBAD explicitly says object not found
                if (firstLine.toLowerCase(Locale.ROOT).contains("not found")
                        || firstLine.toLowerCase(Locale.ROOT).contains("unknown")
                        || firstLine.toLowerCase(Locale.ROOT).contains("identifier not found")) {
                    break;
                }
                continue;
            }
            TargetInfo info = parseSimbadAscii(originalQuery, candidateName, body, mirror, isHostFallback);
            if (info != null) {
                return new TargetResolutionResult(
                        Status.RESOLVED,
                        info,
                        "Resolved via SIMBAD (" + CatalogHttpClient.hostOf(mirror) + ").",
                        List.of()
                );
            }
        }

        if (sawMultiple) {
            return new TargetResolutionResult(Status.MULTIPLE_MATCHES, null, simbadErrorMsg, List.of());
        }

        // 2. Sesame name resolver across mirrors
        List<String> sesameMirrors = CatalogHttpClient.getSesameMirrors(preferHarvard);
        for (String sesameBase : sesameMirrors) {
            String url = sesameBase + encoded;
            MirrorResponse resp = CatalogHttpClient.fetchWithFallback(
                    List.of(sesameBase),
                    m -> url,
                    body -> body.contains("#=") || body.contains("%J") || body.contains("Nothing found"),
                    fetcher,
                    connectTimeout,
                    readTimeout
            );
            allAttempts.addAll(resp.attempts());
            if (!resp.isSuccess()) {
                continue;
            }
            anyServerAnswered = true;
            TargetInfo info = parseSesameResponse(originalQuery, candidateName, resp.body(), sesameBase, isHostFallback);
            if (info != null) {
                return new TargetResolutionResult(
                        Status.RESOLVED,
                        info,
                        "Resolved via Sesame (" + CatalogHttpClient.hostOf(sesameBase) + ").",
                        List.of()
                );
            }
        }

        // 3. NASA Exoplanet Archive TAP fallback
        String escapedAdql = candidateName.replace("'", "''");
        String adql = "select pl_name,hostname,ra,dec,sy_pmra,sy_pmdec from ps where default_flag=1 and "
                + "(upper(pl_name)=upper('" + escapedAdql + "') or upper(hostname)=upper('" + escapedAdql + "'))";
        String exoUrl = CatalogHttpClient.EXOPLANET_ARCHIVE_TAP
                + "?query=" + URLEncoder.encode(adql, StandardCharsets.UTF_8)
                + "&format=tsv";
        MirrorResponse exoResp = CatalogHttpClient.fetchWithFallback(
                List.of(CatalogHttpClient.EXOPLANET_ARCHIVE_TAP),
                m -> exoUrl,
                body -> body.contains("pl_name") && body.contains("ra") && body.contains("dec"),
                fetcher,
                connectTimeout,
                readTimeout
        );
        allAttempts.addAll(exoResp.attempts());
        if (exoResp.isSuccess()) {
            anyServerAnswered = true;
            TargetInfo info = parseExoplanetArchiveTsv(originalQuery, candidateName, exoResp.body(), isHostFallback);
            if (info != null) {
                return new TargetResolutionResult(
                        Status.RESOLVED,
                        info,
                        "Resolved via NASA Exoplanet Archive.",
                        List.of()
                );
            }
        }

        if (anyServerAnswered) {
            String msg = simbadErrorMsg != null && !simbadErrorMsg.isBlank()
                    ? simbadErrorMsg
                    : "Target '" + candidateName + "' was not found in SIMBAD, Sesame, or NASA Exoplanet Archive.";
            return new TargetResolutionResult(Status.NOT_FOUND, null, msg, List.of());
        }

        return new TargetResolutionResult(
                Status.NETWORK_ERROR,
                null,
                "Could not reach any SIMBAD, Sesame, or Exoplanet Archive server. Check internet connection or proxy settings.",
                List.of()
        );
    }

    /**
     * Queries SIMBAD {@code sim-coo} in ASCII format with automatic mirror fallback.
     */
    public static ConeSearchResult queryConeAscii(String coordsText, double radiusArcsec) {
        return queryCone(
                coordsText,
                radiusArcsec,
                "arcsec",
                "ASCII",
                CatalogHttpClient.readUseHarvardPreference(true),
                CatalogHttpClient.defaultFetcher(),
                CatalogHttpClient.DEFAULT_CONNECT_TIMEOUT,
                CatalogHttpClient.DEFAULT_READ_TIMEOUT
        );
    }

    /**
     * Queries SIMBAD {@code sim-coo} in ASCII_TAB format with automatic mirror fallback.
     */
    public static ConeSearchResult queryConeAsciiTab(String coordsText, double radiusArcmin) {
        return queryCone(
                coordsText,
                radiusArcmin,
                "arcmin",
                "ASCII_TAB",
                CatalogHttpClient.readUseHarvardPreference(true),
                CatalogHttpClient.defaultFetcher(),
                CatalogHttpClient.DEFAULT_CONNECT_TIMEOUT,
                CatalogHttpClient.DEFAULT_READ_TIMEOUT
        );
    }

    public static ConeSearchResult queryCone(
            String coordsText,
            double radius,
            String radiusUnit,
            String outputFormat,
            boolean preferHarvard,
            HttpFetcher fetcher,
            Duration connectTimeout,
            Duration readTimeout
    ) {
        String encodedCoords = URLEncoder.encode(coordsText.trim(), StandardCharsets.UTF_8);
        String querySuffix = "sim-coo?CooFrame=ICRS&Coord=" + encodedCoords
                + "&Radius=" + radius
                + "&Radius.unit=" + URLEncoder.encode(radiusUnit, StandardCharsets.UTF_8)
                + "&output.format=" + URLEncoder.encode(outputFormat, StandardCharsets.UTF_8);

        MirrorResponse resp = CatalogHttpClient.fetchWithFallback(
                CatalogHttpClient.getSimbadMirrors(preferHarvard),
                mirror -> mirror + querySuffix,
                body -> body.contains("!!") || body.contains("Number of objects")
                        || body.contains("Object ") || body.contains("#")
                        || body.contains("Coo(") || body.contains("Coordinates("),
                fetcher,
                connectTimeout,
                readTimeout
        );
        if (resp.isSuccess()) {
            return new ConeSearchResult(true, resp.mirror(), resp.body(), "", resp.attempts());
        }
        return new ConeSearchResult(false, null, null, resp.summaryOfFailures(), resp.attempts());
    }

    public static URI buildSimbadIdUri(String objectId, boolean preferHarvard) {
        String base = CatalogHttpClient.getSimbadMirrors(preferHarvard).getFirst();
        String encoded = URLEncoder.encode(objectId.trim(), StandardCharsets.UTF_8);
        return URI.create(base + "sim-id?Ident=" + encoded);
    }

    public static URI buildSimbadConeUri(double raDeg, double decDeg, double radius, String radiusUnit, boolean preferHarvard) {
        String base = CatalogHttpClient.getSimbadMirrors(preferHarvard).getFirst();
        String coord = formatRaSexagesimal(raDeg, 3) + formatDecSexagesimal(decDeg, 2);
        String encoded = URLEncoder.encode(coord, StandardCharsets.UTF_8);
        return URI.create(base + "sim-coo?Coord=" + encoded + "&Radius=" + radius + "&Radius.unit=" + radiusUnit);
    }

    static TargetInfo parseSimbadAscii(
            String queriedName,
            String fallbackName,
            String body,
            String mirror,
            boolean usedHostFallback
    ) {
        if (body == null || body.isBlank()) {
            return null;
        }
        Matcher coordMatcher = SIMBAD_COORDS_PATTERN.matcher(body);
        if (!coordMatcher.find()) {
            return null;
        }
        String coordStr = coordMatcher.group(1).trim();
        double[] radec = parseCoordinatePair(coordStr);
        if (radec == null) {
            return null;
        }

        String resolvedName = fallbackName;
        Matcher objMatcher = SIMBAD_OBJECT_LINE.matcher(body);
        if (objMatcher.find()) {
            String candidate = objMatcher.group(1).trim();
            if (!candidate.isEmpty()) {
                resolvedName = candidate;
            }
        }

        String objectType = "";
        Matcher typeMatcher = SIMBAD_TYPE_IN_HEADER.matcher(body);
        if (typeMatcher.find()) {
            objectType = typeMatcher.group(1).trim();
        } else {
            Matcher type4Matcher = SIMBAD4_TYPE_IN_HEADER.matcher(body);
            if (type4Matcher.find()) {
                objectType = type4Matcher.group(1).trim();
            }
        }

        double pmRa = 0.0;
        double pmDec = 0.0;
        boolean hasPm = false;
        Matcher pmMatcher = SIMBAD_PM_PATTERN.matcher(body);
        if (pmMatcher.find()) {
            try {
                pmRa = Double.parseDouble(pmMatcher.group(1));
                pmDec = Double.parseDouble(pmMatcher.group(2));
                hasPm = true;
            } catch (NumberFormatException ignored) {
                hasPm = false;
            }
        }

        return new TargetInfo(
                queriedName,
                resolvedName,
                normalizeRaDeg(radec[0]),
                clampDecDeg(radec[1]),
                pmRa,
                pmDec,
                hasPm,
                objectType,
                "SIMBAD",
                mirror,
                usedHostFallback,
                body
        );
    }

    static TargetInfo parseSesameResponse(
            String queriedName,
            String fallbackName,
            String body,
            String mirror,
            boolean usedHostFallback
    ) {
        if (body == null || body.isBlank()) {
            return null;
        }
        Matcher posMatcher = SESAME_JPOS_DEG.matcher(body);
        if (!posMatcher.find()) {
            return null;
        }
        double raDeg;
        double decDeg;
        try {
            raDeg = Double.parseDouble(posMatcher.group(1));
            decDeg = Double.parseDouble(posMatcher.group(2));
        } catch (NumberFormatException e) {
            return null;
        }
        if (!Double.isFinite(raDeg) || !Double.isFinite(decDeg)) {
            return null;
        }

        String resolvedName = fallbackName;
        Matcher nameMatcher = SESAME_ONAME.matcher(body);
        if (nameMatcher.find()) {
            String name = nameMatcher.group(1).trim();
            if (!name.isEmpty()) {
                resolvedName = name;
            }
        }

        String objectType = "";
        Matcher typeMatcher = SESAME_TYPE.matcher(body);
        if (typeMatcher.find()) {
            objectType = typeMatcher.group(1).trim();
        }

        double pmRa = 0.0;
        double pmDec = 0.0;
        boolean hasPm = false;
        Matcher pmMatcher = SESAME_PM.matcher(body);
        if (pmMatcher.find()) {
            try {
                pmRa = Double.parseDouble(pmMatcher.group(1));
                pmDec = Double.parseDouble(pmMatcher.group(2));
                hasPm = true;
            } catch (NumberFormatException ignored) {
                hasPm = false;
            }
        }

        return new TargetInfo(
                queriedName,
                resolvedName,
                normalizeRaDeg(raDeg),
                clampDecDeg(decDeg),
                pmRa,
                pmDec,
                hasPm,
                objectType,
                "Sesame",
                mirror,
                usedHostFallback,
                null
        );
    }

    static TargetInfo parseExoplanetArchiveTsv(
            String queriedName,
            String fallbackName,
            String body,
            boolean usedHostFallback
    ) {
        if (body == null || body.isBlank()) {
            return null;
        }
        String[] lines = body.split("\\R");
        int headerIdx = -1;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            headerIdx = i;
            break;
        }
        if (headerIdx < 0 || headerIdx + 1 >= lines.length) {
            return null;
        }
        String[] headers = lines[headerIdx].split("\t", -1);
        int plNameIdx = indexOfIgnoreCase(headers, "pl_name");
        int hostIdx = indexOfIgnoreCase(headers, "hostname");
        int raIdx = indexOfIgnoreCase(headers, "ra");
        int decIdx = indexOfIgnoreCase(headers, "dec");
        int pmRaIdx = indexOfIgnoreCase(headers, "sy_pmra");
        int pmDecIdx = indexOfIgnoreCase(headers, "sy_pmdec");
        if (raIdx < 0 || decIdx < 0) {
            return null;
        }

        for (int i = headerIdx + 1; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            String[] cols = lines[i].split("\t", -1);
            if (cols.length <= Math.max(raIdx, decIdx)) {
                continue;
            }
            double raDeg = parseDoubleOrNaN(cols[raIdx]);
            double decDeg = parseDoubleOrNaN(cols[decIdx]);
            if (!Double.isFinite(raDeg) || !Double.isFinite(decDeg)) {
                continue;
            }
            double pmRa = pmRaIdx >= 0 && pmRaIdx < cols.length ? parseDoubleOrNaN(cols[pmRaIdx]) : Double.NaN;
            double pmDec = pmDecIdx >= 0 && pmDecIdx < cols.length ? parseDoubleOrNaN(cols[pmDecIdx]) : Double.NaN;
            boolean hasPm = Double.isFinite(pmRa) && Double.isFinite(pmDec);

            String resolvedName = fallbackName;
            if (hostIdx >= 0 && hostIdx < cols.length && !cols[hostIdx].trim().isEmpty()) {
                resolvedName = cols[hostIdx].trim();
            } else if (plNameIdx >= 0 && plNameIdx < cols.length && !cols[plNameIdx].trim().isEmpty()) {
                resolvedName = cols[plNameIdx].trim();
            }

            return new TargetInfo(
                    queriedName,
                    resolvedName,
                    normalizeRaDeg(raDeg),
                    clampDecDeg(decDeg),
                    hasPm ? pmRa : 0.0,
                    hasPm ? pmDec : 0.0,
                    hasPm,
                    "Pl/Star",
                    "NASA Exoplanet Archive",
                    CatalogHttpClient.EXOPLANET_ARCHIVE_TAP,
                    usedHostFallback,
                    null
            );
        }
        return null;
    }

    /**
     * Strips a trailing exoplanet designation letter (e.g. {@code "WASP-12 b"} -&gt; {@code "WASP-12"},
     * {@code "TOI-1234b"} -&gt; {@code "TOI-1234"}) while avoiding common non-planet star names.
     *
     * @return host star candidate, or {@code null} if the name does not look like a planet designation
     */
    public static String stripTrailingPlanetLetter(String name) {
        if (name == null) {
            return null;
        }
        String trimmed = name.trim();
        // Only strip when preceded by whitespace or a digit (e.g., "WASP-12 b", "TOI-1234b", "HAT-P-11 b")
        Matcher m = PLANET_LETTER_PATTERN.matcher(trimmed);
        if (!m.matches()) {
            return null;
        }
        String base = m.group(1).trim();
        if (base.length() < 3) {
            return null;
        }
        boolean hadSpace = trimmed.length() - base.length() > 1;
        char lastBaseChar = base.charAt(base.length() - 1);
        if (!hadSpace && !Character.isDigit(lastBaseChar)) {
            return null;
        }
        if (hadSpace && !Character.isDigit(lastBaseChar) && !Character.isUpperCase(lastBaseChar)) {
            return null;
        }
        return base;
    }

    /**
     * Parses a SIMBAD sexagesimal coordinate pair like {@code "06 30 32.796 +29 40 20.26"}
     * or {@code "06:30:32.796 +29:40:20.26"} into {@code [raDeg, decDeg]}.
     */
    public static double[] parseCoordinatePair(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String cleaned = text.trim();
        // Split at +/- sign if present after the RA component
        int signIdx = -1;
        for (int i = 1; i < cleaned.length(); i++) {
            char c = cleaned.charAt(i);
            if (c == '+' || c == '-') {
                signIdx = i;
                break;
            }
        }
        if (signIdx > 0) {
            String raPart = cleaned.substring(0, signIdx).trim();
            String decPart = cleaned.substring(signIdx).trim();
            double raHours = parseSexagesimal(raPart);
            double decDeg = parseSexagesimal(decPart);
            if (Double.isFinite(raHours) && Double.isFinite(decDeg)) {
                return new double[]{raHours * 15.0, decDeg};
            }
        }

        // Fall back to 6 whitespace-separated sexagesimal tokens or 2 decimal tokens
        List<String> tokens = new ArrayList<>();
        Matcher numMatcher = NUMBER_PATTERN.matcher(cleaned);
        while (numMatcher.find()) {
            tokens.add(numMatcher.group());
        }
        if (tokens.size() == 6) {
            double raH = parseSexagesimal(tokens.get(0) + " " + tokens.get(1) + " " + tokens.get(2));
            double decD = parseSexagesimal(tokens.get(3) + " " + tokens.get(4) + " " + tokens.get(5));
            if (Double.isFinite(raH) && Double.isFinite(decD)) {
                return new double[]{raH * 15.0, decD};
            }
        } else if (tokens.size() == 2) {
            double ra = parseDoubleOrNaN(tokens.get(0));
            double dec = parseDoubleOrNaN(tokens.get(1));
            if (Double.isFinite(ra) && Double.isFinite(dec)) {
                return new double[]{ra, dec};
            }
        }
        return null;
    }

    public static double parseSexagesimal(String value) {
        if (value == null || value.isBlank()) {
            return Double.NaN;
        }
        String trimmed = value.trim();
        boolean negative = trimmed.startsWith("-");
        String unsigned = (negative || trimmed.startsWith("+")) ? trimmed.substring(1).trim() : trimmed;
        String[] parts = unsigned.split("[:\\s]+");
        if (parts.length == 0 || parts.length > 3) {
            return Double.NaN;
        }
        try {
            double d = Double.parseDouble(parts[0]);
            double m = parts.length >= 2 ? Double.parseDouble(parts[1]) : 0.0;
            double s = parts.length >= 3 ? Double.parseDouble(parts[2]) : 0.0;
            double abs = Math.abs(d) + m / 60.0 + s / 3600.0;
            return negative ? -abs : abs;
        } catch (NumberFormatException e) {
            return Double.NaN;
        }
    }

    public static String formatRaSexagesimal(double raDeg, int secondsDecimals) {
        double hours = normalizeRaDeg(raDeg) / 15.0;
        return formatSexagesimal(hours, secondsDecimals, false, 24.0);
    }

    public static String formatDecSexagesimal(double decDeg, int secondsDecimals) {
        return formatSexagesimal(clampDecDeg(decDeg), secondsDecimals, true, 90.0);
    }

    private static String formatSexagesimal(double value, int secondsDecimals, boolean includePlus, double wrapLimit) {
        boolean negative = value < 0.0;
        double abs = Math.abs(value);
        double scale = Math.pow(10.0, secondsDecimals);
        double totalSeconds = Math.round(abs * 3600.0 * scale) / scale;
        int degOrHr = (int) (totalSeconds / 3600.0);
        totalSeconds -= degOrHr * 3600.0;
        int min = (int) (totalSeconds / 60.0);
        double sec = totalSeconds - min * 60.0;
        if (!includePlus && degOrHr >= (int) wrapLimit) {
            degOrHr = 0;
        }
        String sign = negative ? "-" : (includePlus ? "+" : "");
        String secFmt = secondsDecimals > 0
                ? String.format(Locale.ROOT, "%0" + (3 + secondsDecimals) + "." + secondsDecimals + "f", sec)
                : String.format(Locale.ROOT, "%02d", (int) Math.round(sec));
        return String.format(Locale.ROOT, "%s%02d:%02d:%s", sign, degOrHr, min, secFmt);
    }

    /**
     * Computes exact spherical angular separation between two sky positions using the Haversine formula.
     */
    public static double angularSeparationArcsec(double ra1Deg, double dec1Deg, double ra2Deg, double dec2Deg) {
        double ra1 = Math.toRadians(ra1Deg);
        double dec1 = Math.toRadians(dec1Deg);
        double ra2 = Math.toRadians(ra2Deg);
        double dec2 = Math.toRadians(dec2Deg);
        double sinHalfDec = Math.sin((dec2 - dec1) * 0.5);
        double sinHalfRa = Math.sin((ra2 - ra1) * 0.5);
        double a = sinHalfDec * sinHalfDec + Math.cos(dec1) * Math.cos(dec2) * sinHalfRa * sinHalfRa;
        double c = 2.0 * Math.atan2(Math.sqrt(Math.min(1.0, a)), Math.sqrt(Math.max(0.0, 1.0 - a)));
        return Math.toDegrees(c) * 3600.0;
    }

    public static double normalizeRaDeg(double raDeg) {
        double r = raDeg % 360.0;
        return r < 0.0 ? r + 360.0 : r;
    }

    public static double clampDecDeg(double decDeg) {
        return Math.max(-90.0, Math.min(90.0, decDeg));
    }

    private static int indexOfIgnoreCase(String[] headers, String target) {
        for (int i = 0; i < headers.length; i++) {
            if (headers[i].trim().equalsIgnoreCase(target)) {
                return i;
            }
        }
        return -1;
    }

    private static double parseDoubleOrNaN(String s) {
        if (s == null) {
            return Double.NaN;
        }
        String trimmed = s.trim();
        if (trimmed.isEmpty()) {
            return Double.NaN;
        }
        try {
            return Double.parseDouble(trimmed);
        } catch (NumberFormatException e) {
            return Double.NaN;
        }
    }

    private static String firstLine(String body) {
        int idx = body.indexOf('\n');
        return (idx >= 0 ? body.substring(0, idx) : body).trim();
    }
}
