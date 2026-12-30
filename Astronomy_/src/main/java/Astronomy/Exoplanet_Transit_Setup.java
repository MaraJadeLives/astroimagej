package Astronomy;

import astroj.ApertureRoi;
import astroj.AstroCanvas;
import astroj.AstroStackWindow;
import astroj.FitsJ;
import astroj.IJU;
import astroj.OverlayCanvas;
import astroj.Photometer;
import astroj.ShapedApertureRoi;
import astroj.StarFinder;
import astroj.WCS;
import astroj.catalog.CatalogHttpClient;
import astroj.catalog.TargetResolver;
import astroj.catalog.VariabilityChecker;
import astroj.util.SkyMapOptions;
import ij.IJ;
import ij.ImagePlus;
import ij.Prefs;
import ij.WindowManager;
import ij.plugin.PlugIn;
import ij.process.ImageStatistics;
import util.BrowserOpener;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSpinner;
import javax.swing.JTable;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.SpinnerNumberModel;
import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Frame;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.text.DecimalFormat;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static astroj.util.SkyMapOptions.FOV_HEIGHT;
import static astroj.util.SkyMapOptions.FOV_PA;
import static astroj.util.SkyMapOptions.FOV_WIDTH;
import static astroj.util.SkyMapOptions.GAIA_DIST_THRESH;
import static astroj.util.SkyMapOptions.GAIA_MAG_THRESH;
import static astroj.util.SkyMapOptions.SHOW_BLEND;
import static astroj.util.SkyMapOptions.SHOW_EBs;
import static astroj.util.SkyMapOptions.SHOW_FOV;
import static astroj.util.SkyMapOptions.SHOW_GAIA;
import static astroj.util.SkyMapOptions.SHOW_MISMATCHES;
import static astroj.util.SkyMapOptions.SHOW_TIC;
import static astroj.util.SkyMapOptions.SHOW_VARS;
import static java.util.Map.entry;

/**
 * Guided setup dialog for exoplanet transit photometry:
 * <ol>
 *   <li>Resolves a target name (e.g. {@code WASP-12 b}, {@code TOI-1234}, {@code HD 189733})
 *       to J2000/ICRS RA/Dec and proper motion using automatic mirror fallback
 *       (SIMBAD mirrors -&gt; Sesame mirrors -&gt; NASA Exoplanet Archive, with host-star fallback).</li>
 *   <li>Finds candidate comparison and check stars in the open plate-solved image and screens
 *       them against SIMBAD TAP, AAVSO VSX ({@code B/vsx/vsx}), and Gaia DR3
 *       ({@code I/355/gaiadr3} {@code VarFlag=VARIABLE}) so variable stars are excluded.</li>
 *   <li>Imports T1, selected non-variable comparison stars, and the designated check star
 *       directly into {@link MultiAperture_}.</li>
 * </ol>
 */
public class Exoplanet_Transit_Setup implements PlugIn {
    private static final Color TARGET_COLOR = new Color(196, 222, 155);
    private static final Color COMP_COLOR = Color.PINK;
    private static final Color CHECK_COLOR = new Color(255, 200, 90);
    private static final Color VAR_ROW_BG = new Color(255, 232, 232);
    private static final Color CHECK_ROW_BG = new Color(255, 246, 214);
    private static final Color TARGET_ROW_BG = new Color(232, 246, 224);

    private ImagePlus imp;
    private AstroStackWindow asw;
    private WCS wcs;

    private JDialog dialog;
    private JTextField targetField;
    private JButton resolveButton;
    private JButton simbadButton;
    private JButton aladinButton;
    private JLabel resolvedNameLabel;
    private JLabel resolvedCoordsLabel;
    private JLabel resolvedMetaLabel;
    private JLabel resolvedPixelLabel;

    private JSpinner compCountSpinner;
    private JCheckBox pickCheckStarBox;
    private JSpinner minFluxSpinner;
    private JSpinner maxFluxSpinner;
    private JSpinner matchRadiusSpinner;
    private JSpinner planningRadiusSpinner;
    private JCheckBox simbadVarBox;
    private JCheckBox vsxVarBox;
    private JCheckBox gaiaVarBox;

    private JButton findStarsButton;
    private JButton setCheckStarButton;
    private JButton applyButton;
    private JButton applyAndLaunchButton;
    private JLabel catalogStatusLabel;

    private CandidateTableModel tableModel;
    private JTable candidateTable;

    private TargetResolver.TargetInfo currentTarget;
    private VariabilityChecker.FieldCatalog lastFieldCatalog;
    private boolean fieldModeIsImageStars;

    @Override
    public void run(String arg) {
        imp = WindowManager.getCurrentImage();
        if (imp != null && imp.getWindow() instanceof AstroStackWindow win) {
            asw = win;
            asw.updateWCS();
            if (asw.hasWCS() && asw.getWCS() != null && asw.getWCS().hasRaDec()) {
                wcs = asw.getWCS();
            }
        } else if (imp != null) {
            WCS candidate = new WCS(imp);
            if (candidate.hasWCS() && candidate.hasRaDec()) {
                wcs = candidate;
            }
        }
        SwingUtilities.invokeLater(this::buildAndShowDialog);
    }

    private void buildAndShowDialog() {
        Frame owner = asw != null ? asw : IJ.getInstance();
        dialog = new JDialog(owner, "Exoplanet Transit Setup", false);
        dialog.setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE);

        JPanel root = new JPanel(new BorderLayout(8, 8));
        root.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));

        JPanel topPanel = new JPanel();
        topPanel.setLayout(new BoxLayout(topPanel, BoxLayout.Y_AXIS));
        topPanel.add(buildTargetPanel());
        topPanel.add(Box.createVerticalStrut(8));
        topPanel.add(buildControlsPanel());
        root.add(topPanel, BorderLayout.NORTH);

        tableModel = new CandidateTableModel();
        candidateTable = new JTable(tableModel);
        candidateTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        candidateTable.setRowHeight(22);
        candidateTable.setAutoCreateRowSorter(true);
        candidateTable.setDefaultRenderer(Object.class, new CandidateCellRenderer());
        configureColumnWidths();

        JPanel tablePanel = new JPanel(new BorderLayout(4, 4));
        tablePanel.setBorder(BorderFactory.createTitledBorder("Target, Comparison & Check Star Variability Check"));
        catalogStatusLabel = new JLabel(hasImageWcs()
                ? "Open WCS image detected. Resolve target name, then click Find Non-Variable Comp/Check Stars."
                : "No WCS-solved image open. Resolve target name to inspect known variable stars in the field.");
        catalogStatusLabel.setFont(catalogStatusLabel.getFont().deriveFont(Font.PLAIN, 11.5f));
        tablePanel.add(catalogStatusLabel, BorderLayout.NORTH);
        tablePanel.add(new JScrollPane(candidateTable), BorderLayout.CENTER);
        root.add(tablePanel, BorderLayout.CENTER);

        root.add(buildFooterPanel(), BorderLayout.SOUTH);

        dialog.setContentPane(root);
        dialog.setSize(960, 620);
        dialog.setLocationRelativeTo(owner);
        dialog.setVisible(true);

        String prefill = detectTargetFromHeader();
        if (prefill != null && !prefill.isBlank()) {
            targetField.setText(prefill);
            resolveTargetAsync();
        }
    }

    private JPanel buildTargetPanel() {
        JPanel panel = new JPanel(new GridBagLayout());
        panel.setBorder(BorderFactory.createTitledBorder("1. Target Resolution (SIMBAD Mirrors -> Sesame -> NASA Exoplanet Archive)"));

        GridBagConstraints gc = new GridBagConstraints();
        gc.insets = new Insets(3, 5, 3, 5);
        gc.anchor = GridBagConstraints.WEST;

        gc.gridx = 0;
        gc.gridy = 0;
        panel.add(new JLabel("Target Name:"), gc);

        targetField = new JTextField(24);
        targetField.setToolTipText("Enter an exoplanet or star name (e.g. WASP-12 b, HAT-P-11, TOI-1234, HD 189733)");
        targetField.addActionListener(_ -> resolveTargetAsync());
        gc.gridx = 1;
        gc.weightx = 1.0;
        gc.fill = GridBagConstraints.HORIZONTAL;
        panel.add(targetField, gc);

        gc.weightx = 0.0;
        gc.fill = GridBagConstraints.NONE;
        gc.gridx = 2;
        resolveButton = new JButton("Resolve Target");
        resolveButton.addActionListener(_ -> resolveTargetAsync());
        panel.add(resolveButton, gc);

        gc.gridx = 3;
        simbadButton = new JButton("SIMBAD");
        simbadButton.setEnabled(false);
        simbadButton.addActionListener(_ -> openCurrentInSimbad());
        panel.add(simbadButton, gc);

        gc.gridx = 4;
        aladinButton = new JButton("Aladin");
        aladinButton.setEnabled(false);
        aladinButton.addActionListener(_ -> openCurrentInAladin());
        panel.add(aladinButton, gc);

        resolvedNameLabel = new JLabel("Name: -");
        resolvedCoordsLabel = new JLabel("RA/Dec (J2000): -");
        resolvedMetaLabel = new JLabel("Source: -");
        resolvedPixelLabel = new JLabel("Image pixel: " + (hasImageWcs() ? "resolve target to locate" : "no WCS image open"));

        gc.gridy = 1;
        gc.gridx = 0;
        gc.gridwidth = 2;
        panel.add(resolvedNameLabel, gc);
        gc.gridx = 2;
        gc.gridwidth = 3;
        panel.add(resolvedCoordsLabel, gc);

        gc.gridy = 2;
        gc.gridx = 0;
        gc.gridwidth = 2;
        panel.add(resolvedMetaLabel, gc);
        gc.gridx = 2;
        gc.gridwidth = 3;
        panel.add(resolvedPixelLabel, gc);

        return panel;
    }

    private JPanel buildControlsPanel() {
        JPanel panel = new JPanel();
        panel.setLayout(new BoxLayout(panel, BoxLayout.Y_AXIS));
        panel.setBorder(BorderFactory.createTitledBorder("2. Comparison & Check Star Screening"));

        JPanel row1 = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
        compCountSpinner = new JSpinner(new SpinnerNumberModel(5, 1, 30, 1));
        pickCheckStarBox = new JCheckBox("Designate non-variable Check star", true);
        minFluxSpinner = new JSpinner(new SpinnerNumberModel(30, 1, 99, 5));
        maxFluxSpinner = new JSpinner(new SpinnerNumberModel(300, 105, 5000, 25));
        matchRadiusSpinner = new JSpinner(new SpinnerNumberModel(
                MultiAperture_.VARIABLE_MATCH_RADIUS_ARCSEC.get().doubleValue(), 0.5, 60.0, 0.5));
        planningRadiusSpinner = new JSpinner(new SpinnerNumberModel(15.0, 1.0, 120.0, 1.0));

        row1.add(new JLabel("Comp stars:"));
        row1.add(compCountSpinner);
        row1.add(pickCheckStarBox);
        row1.add(new JLabel("Flux % vs T1:"));
        row1.add(minFluxSpinner);
        row1.add(new JLabel("-"));
        row1.add(maxFluxSpinner);
        row1.add(new JLabel("Var match (\"):"));
        row1.add(matchRadiusSpinner);
        if (!hasImageWcs()) {
            row1.add(new JLabel("Field radius ('):"));
            row1.add(planningRadiusSpinner);
        }

        JPanel row2 = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
        simbadVarBox = new JCheckBox("SIMBAD TAP", MultiAperture_.CHECK_SIMBAD_VARS.get());
        vsxVarBox = new JCheckBox("AAVSO VSX", MultiAperture_.CHECK_VSX_VARS.get());
        gaiaVarBox = new JCheckBox("Gaia DR3 VarFlag", MultiAperture_.CHECK_GAIA_VARS.get());

        simbadVarBox.addActionListener(_ -> MultiAperture_.CHECK_SIMBAD_VARS.set(simbadVarBox.isSelected()));
        vsxVarBox.addActionListener(_ -> MultiAperture_.CHECK_VSX_VARS.set(vsxVarBox.isSelected()));
        gaiaVarBox.addActionListener(_ -> MultiAperture_.CHECK_GAIA_VARS.set(gaiaVarBox.isSelected()));

        findStarsButton = new JButton(hasImageWcs() ? "Find Non-Variable Comp/Check Stars" : "Check Field Variable Stars");
        findStarsButton.setEnabled(false);
        findStarsButton.addActionListener(_ -> runFieldScreeningAsync());

        setCheckStarButton = new JButton("Set Selected as Check Star");
        setCheckStarButton.setEnabled(false);
        setCheckStarButton.addActionListener(_ -> promoteSelectedToCheckStar());

        row2.add(new JLabel("Catalogs:"));
        row2.add(simbadVarBox);
        row2.add(vsxVarBox);
        row2.add(gaiaVarBox);
        row2.add(Box.createHorizontalStrut(12));
        row2.add(findStarsButton);
        row2.add(setCheckStarButton);

        panel.add(row1);
        panel.add(row2);
        return panel;
    }

    private JPanel buildFooterPanel() {
        JPanel footer = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 4));
        applyButton = new JButton("Apply Apertures");
        applyButton.setEnabled(false);
        applyButton.addActionListener(_ -> applyApertures(false));

        applyAndLaunchButton = new JButton("Apply & Launch Multi-Aperture");
        applyAndLaunchButton.setEnabled(false);
        applyAndLaunchButton.addActionListener(_ -> applyApertures(true));

        JButton closeButton = new JButton("Close");
        closeButton.addActionListener(_ -> dialog.dispose());

        footer.add(applyButton);
        footer.add(applyAndLaunchButton);
        footer.add(closeButton);
        return footer;
    }

    private void configureColumnWidths() {
        int[] widths = {42, 108, 65, 65, 86, 86, 75, 62, 320};
        for (int i = 0; i < widths.length && i < candidateTable.getColumnCount(); i++) {
            candidateTable.getColumnModel().getColumn(i).setPreferredWidth(widths[i]);
        }
    }

    private boolean hasImageWcs() {
        return imp != null && wcs != null && wcs.hasWCS() && wcs.hasRaDec();
    }

    private String detectTargetFromHeader() {
        if (imp == null) {
            return null;
        }
        FitsJ.Header header = FitsJ.getHeader(imp);
        if (header == null) {
            return null;
        }
        for (String key : new String[]{"OBJECT", "OBJNAME", "TARGET"}) {
            int idx = FitsJ.findCardWithKey(key, header);
            if (idx >= 0) {
                String value = FitsJ.getCardStringValue(header.cards()[idx]);
                if (value != null && !value.trim().isEmpty()) {
                    return value.trim();
                }
            }
        }
        return null;
    }

    private void resolveTargetAsync() {
        String name = targetField.getText().trim();
        if (name.isEmpty()) {
            JOptionPane.showMessageDialog(dialog, "Enter a target name to resolve.", "Target Name Required", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        resolveButton.setEnabled(false);
        findStarsButton.setEnabled(false);
        simbadButton.setEnabled(false);
        aladinButton.setEnabled(false);
        resolvedNameLabel.setText("Resolving '" + name + "'...");
        resolvedCoordsLabel.setText("RA/Dec (J2000): ...");
        resolvedMetaLabel.setText("Source: trying mirrors...");
        boolean preferHarvard = Prefs.get("coords.useHarvard", true);

        new SwingWorker<TargetResolver.TargetResolutionResult, Void>() {
            @Override
            protected TargetResolver.TargetResolutionResult doInBackground() {
                return TargetResolver.resolve(
                        name,
                        preferHarvard,
                        CatalogHttpClient.defaultFetcher(),
                        CatalogHttpClient.DEFAULT_CONNECT_TIMEOUT,
                        CatalogHttpClient.DEFAULT_READ_TIMEOUT
                );
            }

            @Override
            protected void done() {
                resolveButton.setEnabled(true);
                try {
                    TargetResolver.TargetResolutionResult result = get();
                    if (!result.isResolved()) {
                        currentTarget = null;
                        resolvedNameLabel.setText("Name: unresolved");
                        resolvedCoordsLabel.setText("RA/Dec (J2000): -");
                        resolvedMetaLabel.setText("Error: " + result.message());
                        resolvedPixelLabel.setText("Image pixel: -");
                        JOptionPane.showMessageDialog(dialog, result.message(), "Target Resolution Failed", JOptionPane.WARNING_MESSAGE);
                        return;
                    }
                    currentTarget = result.target();
                    String nameText = "Name: " + currentTarget.resolvedName();
                    if (currentTarget.usedHostFallback()) {
                        nameText += "  (host star fallback for " + currentTarget.queriedName() + ")";
                    }
                    resolvedNameLabel.setText(nameText);
                    resolvedCoordsLabel.setText(String.format(Locale.ROOT,
                            "RA/Dec (J2000): %s  %s  (%.6f°, %+.6f°)",
                            currentTarget.raSexagesimal(),
                            currentTarget.decSexagesimal(),
                            currentTarget.raDeg(),
                            currentTarget.decDeg()));
                    String pmText = currentTarget.hasProperMotion()
                            ? String.format(Locale.ROOT, " | PM: %.2f, %.2f mas/yr", currentTarget.pmRaMasYr(), currentTarget.pmDecMasYr())
                            : "";
                    String typeText = currentTarget.objectType().isBlank() ? "" : " | Type: " + currentTarget.objectType();
                    resolvedMetaLabel.setText("Source: " + currentTarget.sourceService()
                            + " (" + CatalogHttpClient.hostOf(currentTarget.sourceMirror()) + ")"
                            + typeText + pmText);
                    simbadButton.setEnabled(true);
                    aladinButton.setEnabled(true);
                    findStarsButton.setEnabled(true);

                    if (hasImageWcs()) {
                        double[] xy = wcs.radecToPixels(currentTarget.raDeg(), currentTarget.decDeg());
                        if (xy != null && xy[0] >= 0 && xy[0] < imp.getWidth() && xy[1] >= 0 && xy[1] < imp.getHeight()) {
                            resolvedPixelLabel.setText(String.format(Locale.ROOT, "Image pixel: (%.2f, %.2f) [in frame]", xy[0], xy[1]));
                        } else if (xy != null) {
                            resolvedPixelLabel.setText(String.format(Locale.ROOT, "Image pixel: (%.2f, %.2f) [OUTSIDE frame!]", xy[0], xy[1]));
                        } else {
                            resolvedPixelLabel.setText("Image pixel: outside tangent plane");
                        }
                    }
                } catch (Exception ex) {
                    resolvedMetaLabel.setText("Error: " + ex.getMessage());
                }
            }
        }.execute();
    }

    private void runFieldScreeningAsync() {
        if (currentTarget == null) {
            return;
        }
        double matchRadius = ((Number) matchRadiusSpinner.getValue()).doubleValue();
        MultiAperture_.VARIABLE_MATCH_RADIUS_ARCSEC.set(matchRadius);
        int desiredComps = ((Number) compCountSpinner.getValue()).intValue();
        boolean pickCheck = pickCheckStarBox.isSelected();
        double minFluxPct = ((Number) minFluxSpinner.getValue()).doubleValue();
        double maxFluxPct = ((Number) maxFluxSpinner.getValue()).doubleValue();
        boolean preferHarvard = Prefs.get("coords.useHarvard", true);

        var options = new VariabilityChecker.Options(
                simbadVarBox.isSelected(),
                vsxVarBox.isSelected(),
                gaiaVarBox.isSelected(),
                matchRadius,
                preferHarvard
        );

        findStarsButton.setEnabled(false);
        applyButton.setEnabled(false);
        applyAndLaunchButton.setEnabled(false);
        setCheckStarButton.setEnabled(false);
        catalogStatusLabel.setForeground(Color.DARK_GRAY);
        catalogStatusLabel.setText("Querying variability catalogs with mirror fallback...");

        new SwingWorker<List<CandidateRow>, Void>() {
            VariabilityChecker.FieldCatalog catalog;
            boolean imageMode;

            @Override
            protected List<CandidateRow> doInBackground() {
                if (hasImageWcs()) {
                    imageMode = true;
                    double[] center = wcs.getCenterRadec();
                    double radiusArcmin = wcs.getRadius() * 60.0 + 1.0;
                    catalog = VariabilityChecker.queryField(center[0], center[1], radiusArcmin, options);
                    return buildImageCandidates(catalog, currentTarget, desiredComps, pickCheck, minFluxPct, maxFluxPct, matchRadius);
                } else {
                    imageMode = false;
                    double radiusArcmin = ((Number) planningRadiusSpinner.getValue()).doubleValue();
                    catalog = VariabilityChecker.queryField(currentTarget.raDeg(), currentTarget.decDeg(), radiusArcmin, options);
                    return buildPlanningRows(catalog, currentTarget, matchRadius);
                }
            }

            @Override
            protected void done() {
                findStarsButton.setEnabled(true);
                try {
                    List<CandidateRow> rows = get();
                    lastFieldCatalog = catalog;
                    fieldModeIsImageStars = imageMode;
                    tableModel.setRows(rows);

                    String statusText = catalog.statusSummary();
                    if (catalog.hasAnyFailure()) {
                        catalogStatusLabel.setForeground(new Color(165, 85, 0));
                        statusText = "WARNING - partial catalog coverage | " + statusText;
                    } else {
                        catalogStatusLabel.setForeground(new Color(20, 110, 45));
                    }
                    catalogStatusLabel.setText(statusText);

                    boolean canApply = imageMode && !rows.isEmpty();
                    applyButton.setEnabled(canApply);
                    applyAndLaunchButton.setEnabled(canApply);
                    setCheckStarButton.setEnabled(canApply);
                } catch (Exception ex) {
                    catalogStatusLabel.setForeground(Color.RED.darker());
                    catalogStatusLabel.setText("Field screening error: " + ex.getMessage());
                }
            }
        }.execute();
    }

    private List<CandidateRow> buildImageCandidates(
            VariabilityChecker.FieldCatalog catalog,
            TargetResolver.TargetInfo target,
            int desiredComps,
            boolean pickCheck,
            double minFluxPct,
            double maxFluxPct,
            double matchRadiusArcsec
    ) {
        List<CandidateRow> rows = new ArrayList<>();
        double apRadius = Prefs.get("aperture.radius", 12.0);
        double rBack1 = Prefs.get("aperture.rback1", 20.0);
        double rBack2 = Prefs.get("aperture.rback2", 30.0);

        double[] txy = wcs.radecToPixels(target.raDeg(), target.decDeg());
        double tx = txy != null ? txy[0] : Double.NaN;
        double ty = txy != null ? txy[1] : Double.NaN;
        if (!Double.isFinite(tx) || !Double.isFinite(ty)) {
            return rows;
        }

        double t1Flux = measureSourceFlux(tx, ty, apRadius, rBack1, rBack2);
        VariabilityChecker.VariableMatch targetHit = catalog.findClosestMatch(target.raDeg(), target.decDeg(), matchRadiusArcsec);
        rows.add(new CandidateRow(
                true,
                Role.TARGET,
                tx, ty,
                target.raDeg(), target.decDeg(),
                100.0,
                0.0,
                targetHit != null,
                targetHit != null ? "Target note: " + targetHit.shortDescription() : "Target"
        ));

        ImageStatistics stats = imp.getStatistics(ImageStatistics.MEAN | ImageStatistics.STD_DEV | ImageStatistics.MIN_MAX);
        double minPeak = stats.mean + Math.max(3.0 * stats.stdDev, 1.0);
        double maxPeak = stats.max * 0.90;
        var maxima = StarFinder.findLocalMaxima(imp, minPeak, maxPeak, (int) Math.ceil(2.0 * apRadius), 3.0, null, null);

        double minSepPx = Math.max(2.5 * apRadius, 8.0);
        List<CandidateRow> found = new ArrayList<>();
        for (StarFinder.CoordinateMaxima cm : maxima.coordinateMaximas()) {
            double x = cm.x();
            double y = cm.y();
            if (x < rBack2 || y < rBack2 || x > imp.getWidth() - rBack2 || y > imp.getHeight() - rBack2) {
                continue;
            }
            if (Math.hypot(x - tx, y - ty) < minSepPx) {
                continue;
            }
            double flux = measureSourceFlux(x, y, apRadius, rBack1, rBack2);
            if (!Double.isFinite(flux) || flux <= 0) {
                continue;
            }
            double relPct = (Double.isFinite(t1Flux) && t1Flux > 0) ? (flux / t1Flux) * 100.0 : Double.NaN;
            if (Double.isFinite(relPct) && (relPct < minFluxPct || relPct > maxFluxPct)) {
                continue;
            }
            double[] radec = wcs.pixels2wcs(new double[]{x, y});
            if (radec == null || !Double.isFinite(radec[0]) || !Double.isFinite(radec[1])) {
                continue;
            }
            double distArcmin = TargetResolver.angularSeparationArcsec(target.raDeg(), target.decDeg(), radec[0], radec[1]) / 60.0;
            VariabilityChecker.VariableMatch hit = catalog.findClosestMatch(radec[0], radec[1], matchRadiusArcsec);
            boolean isVar = hit != null;
            String note = isVar ? hit.shortDescription() : "Clean (not in queried var catalogs)";
            found.add(new CandidateRow(false, isVar ? Role.EXCLUDED_VAR : Role.CANDIDATE,
                    x, y, radec[0], radec[1], relPct, distArcmin, isVar, note));
        }

        // Rank by closeness to 100% of T1 flux and proximity to T1
        found.sort(Comparator.comparingDouble(row -> {
            double fluxPenalty = Double.isFinite(row.relFluxPct) ? Math.abs(Math.log(Math.max(row.relFluxPct, 1.0) / 100.0)) : 2.0;
            double distPenalty = row.distArcmin / 15.0;
            return fluxPenalty + 0.35 * distPenalty;
        }));

        int assignedComps = 0;
        boolean assignedCheck = !pickCheck;
        for (CandidateRow row : found) {
            if (!row.isVariable) {
                if (assignedComps < desiredComps) {
                    row.selected = true;
                    row.role = Role.COMP;
                    assignedComps++;
                } else if (!assignedCheck) {
                    row.selected = true;
                    row.role = Role.CHECK;
                    assignedCheck = true;
                }
            }
        }
        rows.addAll(found);
        return rows;
    }

    private List<CandidateRow> buildPlanningRows(
            VariabilityChecker.FieldCatalog catalog,
            TargetResolver.TargetInfo target,
            double matchRadiusArcsec
    ) {
        List<CandidateRow> rows = new ArrayList<>();
        VariabilityChecker.VariableMatch targetHit = catalog.findClosestMatch(target.raDeg(), target.decDeg(), matchRadiusArcsec);
        rows.add(new CandidateRow(
                true,
                Role.TARGET,
                Double.NaN, Double.NaN,
                target.raDeg(), target.decDeg(),
                100.0,
                0.0,
                targetHit != null,
                targetHit != null ? targetHit.shortDescription() : "Target"
        ));
        for (VariabilityChecker.VariableSource src : catalog.sources()) {
            double distArcmin = TargetResolver.angularSeparationArcsec(target.raDeg(), target.decDeg(), src.raDeg(), src.decDeg()) / 60.0;
            String desc = src.catalog().displayName() + ": " + src.varType()
                    + (src.name().isBlank() ? "" : " (" + src.name() + ")")
                    + (src.details().isBlank() ? "" : " [" + src.details() + "]");
            rows.add(new CandidateRow(
                    false, Role.EXCLUDED_VAR,
                    Double.NaN, Double.NaN,
                    src.raDeg(), src.decDeg(),
                    Double.NaN,
                    distArcmin,
                    true,
                    desc
            ));
        }
        rows.sort(Comparator.comparingDouble(r -> r.distArcmin));
        return rows;
    }

    private double measureSourceFlux(double x, double y, double radius, double rBack1, double rBack2) {
        try {
            Photometer photom = new Photometer(imp.getCalibration(), true);
            photom.setRemoveBackStars(true);
            photom.setUsePlane(false);
            photom.measure(imp, true, x, y, radius, rBack1, rBack2);
            return photom.sourceBrightness();
        } catch (Exception e) {
            return Double.NaN;
        }
    }

    private void promoteSelectedToCheckStar() {
        int viewRow = candidateTable.getSelectedRow();
        if (viewRow < 0) {
            return;
        }
        int modelRow = candidateTable.convertRowIndexToModel(viewRow);
        CandidateRow row = tableModel.getRow(modelRow);
        if (row.role == Role.TARGET) {
            return;
        }
        if (row.isVariable) {
            int choice = JOptionPane.showConfirmDialog(
                    dialog,
                    "This star matched a known variable catalog entry:\n" + row.variabilityNote + "\n\nUse it as Check star anyway?",
                    "Variable Star Warning",
                    JOptionPane.YES_NO_OPTION,
                    JOptionPane.WARNING_MESSAGE
            );
            if (choice != JOptionPane.YES_OPTION) {
                return;
            }
        }
        for (CandidateRow other : tableModel.rows) {
            if (other.role == Role.CHECK) {
                other.role = other.selected ? Role.COMP : (other.isVariable ? Role.EXCLUDED_VAR : Role.CANDIDATE);
            }
        }
        row.role = Role.CHECK;
        row.selected = true;
        tableModel.fireTableDataChanged();
    }

    private void applyApertures(boolean launchMultiAperture) {
        if (!fieldModeIsImageStars || imp == null || !hasImageWcs()) {
            return;
        }
        List<CandidateRow> chosen = new ArrayList<>();
        int variableOverrideCount = 0;
        for (CandidateRow row : tableModel.rows) {
            if (row.role == Role.TARGET || row.selected) {
                chosen.add(row);
                if (row.role != Role.TARGET && row.isVariable) {
                    variableOverrideCount++;
                }
            }
        }
        if (chosen.isEmpty()) {
            return;
        }
        if (variableOverrideCount > 0) {
            int confirm = JOptionPane.showConfirmDialog(
                    dialog,
                    variableOverrideCount + " selected comparison/check star(s) matched a known variable catalog.\nProceed anyway?",
                    "Variable Star Selected",
                    JOptionPane.YES_NO_OPTION,
                    JOptionPane.WARNING_MESSAGE
            );
            if (confirm != JOptionPane.YES_OPTION) {
                return;
            }
        }

        // Guarantee target is first (T1)
        chosen.sort((a, b) -> {
            if (a.role == Role.TARGET && b.role != Role.TARGET) return -1;
            if (b.role == Role.TARGET && a.role != Role.TARGET) return 1;
            if (a.role == Role.COMP && b.role == Role.CHECK) return -1;
            if (b.role == Role.COMP && a.role == Role.CHECK) return 1;
            return Double.compare(a.distArcmin, b.distArcmin);
        });

        DecimalFormat eight = new DecimalFormat("0.00000000", IJU.dfs);
        StringBuilder xs = new StringBuilder();
        StringBuilder ys = new StringBuilder();
        StringBuilder ras = new StringBuilder();
        StringBuilder decs = new StringBuilder();
        StringBuilder refs = new StringBuilder();
        StringBuilder aligns = new StringBuilder();
        StringBuilder cents = new StringBuilder();
        StringBuilder mags = new StringBuilder();

        double radius = Prefs.get("aperture.radius", 20);
        double rBack1 = Prefs.get("aperture.rback1", 30);
        double rBack2 = Prefs.get("aperture.rback2", 40);
        boolean showSkyOverlay = Prefs.get("aperture.skyoverlay", false);

        OverlayCanvas oc = OverlayCanvas.getOverlayCanvas(imp);
        AstroCanvas ac = (oc instanceof AstroCanvas astroCanvas) ? astroCanvas : null;
        if (ac != null) {
            ac.removeApertureRois();
        }

        List<ShapedApertureRoi> shaped = new ArrayList<>(chosen.size());
        int checkApNumber = -1;
        for (int i = 0; i < chosen.size(); i++) {
            CandidateRow row = chosen.get(i);
            boolean isRef = row.role != Role.TARGET;
            if (i > 0) {
                xs.append(',');
                ys.append(',');
                ras.append(',');
                decs.append(',');
                refs.append(',');
                aligns.append(',');
                cents.append(',');
                mags.append(',');
            }
            xs.append((float) row.x);
            ys.append((float) row.y);
            ras.append(eight.format(row.raDeg));
            decs.append(eight.format(row.decDeg));
            refs.append(isRef);
            aligns.append("true");
            cents.append("true");
            mags.append("99.999");

            String label;
            Color color;
            if (row.role == Role.TARGET) {
                label = "T" + (i + 1);
                color = TARGET_COLOR;
            } else if (row.role == Role.CHECK) {
                label = "C" + (i + 1) + " (CHK)";
                color = CHECK_COLOR;
                checkApNumber = i + 1;
            } else {
                label = "C" + (i + 1);
                color = COMP_COLOR;
            }

            ApertureRoi roi = new ApertureRoi(row.x, row.y, radius, rBack1, rBack2, Double.NaN, true);
            roi.setAppearance(true, true, showSkyOverlay, true, true, color, label, Double.NaN);
            roi.setAMag(99.999);
            roi.setRadec(row.raDeg, row.decDeg);
            roi.setIsCentroid(true);
            roi.setImage(imp);
            shaped.add(ShapedApertureRoi.fromApertureRoi(roi));
            if (ac != null) {
                ac.add(roi);
            }
        }

        Prefs.set("multiaperture.xapertures", xs.toString());
        Prefs.set("multiaperture.yapertures", ys.toString());
        Prefs.set("multiaperture.raapertures", ras.toString());
        Prefs.set("multiaperture.decapertures", decs.toString());
        Prefs.set("multiaperture.isrefstar", refs.toString());
        Prefs.set("multiaperture.centroidstar", cents.toString());
        Prefs.set("multiaperture.isalignstar", aligns.toString());
        Prefs.set("multiaperture.absmagapertures", mags.toString());
        Prefs.set("multiaperture.import.xapertures", xs.toString());
        Prefs.set("multiaperture.import.yapertures", ys.toString());
        Prefs.set("multiaperture.import.raapertures", ras.toString());
        Prefs.set("multiaperture.import.decapertures", decs.toString());
        Prefs.set("multiaperture.import.isrefstar", refs.toString());
        Prefs.set("multiaperture.import.centroidstar", cents.toString());
        Prefs.set("multiaperture.import.isalignstar", aligns.toString());
        Prefs.set("multiaperture.import.absmagapertures", mags.toString());
        Prefs.set("multiaperture.usewcs", true);
        MultiAperture_.apLoading.set(MultiAperture_.ApLoading.IMPORTED);
        MultiAperture_.SHAPED_IMPORTED_APS.set(shaped);

        if (ac != null) {
            ac.repaint();
        }

        IJ.log("Exoplanet Transit Setup applied " + chosen.size() + " aperture(s) for "
                + (currentTarget != null ? currentTarget.resolvedName() : targetField.getText().trim())
                + (checkApNumber > 0 ? " (designated Check star: C" + checkApNumber + ")" : "")
                + (lastFieldCatalog != null ? " | " + lastFieldCatalog.statusSummary() : ""));

        if (launchMultiAperture) {
            dialog.dispose();
            SwingUtilities.invokeLater(() -> IJ.runPlugIn("Astronomy.MultiAperture_", ""));
        }
    }

    private void openCurrentInSimbad() {
        if (currentTarget == null) {
            return;
        }
        try {
            boolean preferHarvard = Prefs.get("coords.useHarvard", true);
            BrowserOpener.openURL(TargetResolver.buildSimbadIdUri(currentTarget.resolvedName(), preferHarvard).toString());
        } catch (Exception ex) {
            IJ.showMessage("SIMBAD Access Error", "Could not open SIMBAD URL: " + ex.getMessage());
        }
    }

    private void openCurrentInAladin() {
        if (currentTarget == null) {
            return;
        }
        try {
            var uri = BrowserOpener.buildURL("https://astro.swarthmore.edu/transits/aladin.html", Map.ofEntries(
                    entry("name", currentTarget.resolvedName()),
                    entry("ra", String.format(Locale.ROOT, "%.6f", currentTarget.raDeg())),
                    entry("dec", String.format(Locale.ROOT, "%.6f", currentTarget.decDeg())),
                    entry("showBlends", SkyMapOptions.normalize(SHOW_BLEND)),
                    entry("showGaia", SkyMapOptions.normalize(SHOW_GAIA)),
                    entry("showTIC", SkyMapOptions.normalize(SHOW_TIC)),
                    entry("showEBs", SkyMapOptions.normalize(SHOW_EBs)),
                    entry("showVars", SkyMapOptions.normalize(SHOW_VARS)),
                    entry("showMismatches", SkyMapOptions.normalize(SHOW_MISMATCHES)),
                    entry("gaiaDistThresh", GAIA_DIST_THRESH.get()),
                    entry("gaiaMagThresh", GAIA_MAG_THRESH.get()),
                    entry("showFov", SkyMapOptions.normalize(SHOW_FOV)),
                    entry("fovHeight", FOV_HEIGHT.get()),
                    entry("fovWidth", FOV_WIDTH.get()),
                    entry("fovPA", FOV_PA.get())
            )).toURI();
            BrowserOpener.openURL(uri.toString());
        } catch (Exception ex) {
            IJ.showMessage("Aladin Access Error", "Could not open Aladin URL: " + ex.getMessage());
        }
    }

    private enum Role {
        TARGET("T1 Target"),
        COMP("Comp"),
        CHECK("Check"),
        EXCLUDED_VAR("Excluded (Var)"),
        CANDIDATE("Candidate");

        private final String label;

        Role(String label) {
            this.label = label;
        }

        @Override
        public String toString() {
            return label;
        }
    }

    private static final class CandidateRow {
        boolean selected;
        Role role;
        final double x;
        final double y;
        final double raDeg;
        final double decDeg;
        final double relFluxPct;
        final double distArcmin;
        final boolean isVariable;
        final String variabilityNote;

        CandidateRow(boolean selected, Role role, double x, double y, double raDeg, double decDeg,
                     double relFluxPct, double distArcmin, boolean isVariable, String variabilityNote) {
            this.selected = selected;
            this.role = role;
            this.x = x;
            this.y = y;
            this.raDeg = raDeg;
            this.decDeg = decDeg;
            this.relFluxPct = relFluxPct;
            this.distArcmin = distArcmin;
            this.isVariable = isVariable;
            this.variabilityNote = variabilityNote;
        }
    }

    private final class CandidateTableModel extends AbstractTableModel {
        private final String[] columns = {"Use", "Role", "X (px)", "Y (px)", "RA (deg)", "Dec (deg)", "Flux %", "Dist (')", "Variability Status"};
        private final List<CandidateRow> rows = new ArrayList<>();

        void setRows(List<CandidateRow> newRows) {
            rows.clear();
            rows.addAll(newRows);
            fireTableDataChanged();
        }

        CandidateRow getRow(int idx) {
            return rows.get(idx);
        }

        @Override
        public int getRowCount() {
            return rows.size();
        }

        @Override
        public int getColumnCount() {
            return columns.length;
        }

        @Override
        public String getColumnName(int column) {
            return columns[column];
        }

        @Override
        public Class<?> getColumnClass(int columnIndex) {
            return columnIndex == 0 ? Boolean.class : String.class;
        }

        @Override
        public boolean isCellEditable(int rowIndex, int columnIndex) {
            return columnIndex == 0 && fieldModeIsImageStars && rows.get(rowIndex).role != Role.TARGET;
        }

        @Override
        public Object getValueAt(int rowIndex, int columnIndex) {
            CandidateRow row = rows.get(rowIndex);
            return switch (columnIndex) {
                case 0 -> row.selected;
                case 1 -> row.role.toString();
                case 2 -> Double.isFinite(row.x) ? String.format(Locale.ROOT, "%.1f", row.x) : "-";
                case 3 -> Double.isFinite(row.y) ? String.format(Locale.ROOT, "%.1f", row.y) : "-";
                case 4 -> String.format(Locale.ROOT, "%.5f", row.raDeg);
                case 5 -> String.format(Locale.ROOT, "%+.5f", row.decDeg);
                case 6 -> Double.isFinite(row.relFluxPct) ? String.format(Locale.ROOT, "%.1f%%", row.relFluxPct) : "-";
                case 7 -> String.format(Locale.ROOT, "%.2f", row.distArcmin);
                case 8 -> row.variabilityNote;
                default -> "";
            };
        }

        @Override
        public void setValueAt(Object aValue, int rowIndex, int columnIndex) {
            if (columnIndex == 0 && aValue instanceof Boolean checked) {
                CandidateRow row = rows.get(rowIndex);
                if (row.role == Role.TARGET) {
                    return;
                }
                row.selected = checked;
                if (checked && row.role != Role.CHECK) {
                    row.role = Role.COMP;
                } else if (!checked) {
                    row.role = row.isVariable ? Role.EXCLUDED_VAR : Role.CANDIDATE;
                }
                fireTableRowsUpdated(rowIndex, rowIndex);
            }
        }
    }

    private final class CandidateCellRenderer extends DefaultTableCellRenderer {
        @Override
        public Component getTableCellRendererComponent(JTable table, Object value, boolean isSelected,
                                                       boolean hasFocus, int row, int column) {
            Component c = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column);
            if (!isSelected) {
                int modelRow = table.convertRowIndexToModel(row);
                CandidateRow candidate = tableModel.getRow(modelRow);
                if (candidate.role == Role.TARGET) {
                    c.setBackground(TARGET_ROW_BG);
                } else if (candidate.role == Role.CHECK) {
                    c.setBackground(CHECK_ROW_BG);
                } else if (candidate.isVariable) {
                    c.setBackground(VAR_ROW_BG);
                } else {
                    c.setBackground(Color.WHITE);
                }
            }
            return c;
        }
    }
}
