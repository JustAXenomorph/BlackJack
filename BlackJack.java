import javax.swing.*;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.awt.event.*;
import java.io.*;
import javax.sound.sampled.*;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.LinkedList;
import java.util.Map;
import java.util.HashMap;

/**
 * Simple Blackjack GUI (player vs dealer) using Swing.
 * - Betting and bankroll persistence (bankroll.txt)
 * - Dealer soft-17 rule is read from blackjack.conf (dealerHitsSoft17=true|false)
 * - Supports Hit, Stand, Double, New Round
 * Note: splitting and insurance are omitted in the GUI for clarity.
 */
public class BlackJack extends JFrame {
    private static final long serialVersionUID = 1L;
    // Night mode toggle (true = night theme). Mutable so we can toggle at runtime.
    // Default to light mode (false). Persisted to blackjack.conf by loadConfig()/saveConfig().
    private static boolean NIGHT_MODE = false;
    // shared felt texture used by background and card areas (regenerated when theme changes)
    private static TexturePaint FELT_TEXTURE = createFeltTexture();

    // UI elements we need to update when toggling theme
    private javax.swing.border.TitledBorder dealerTb;
    private javax.swing.border.TitledBorder playerTb;
    private JMenuBar menuBar;

    // Game state
    private Deck deck;
    private Hand player;
    private Hand dealer;
    // track consecutive full-round losses for bad-luck protection
    private int consecutiveLosses = 0;
    // Superluck state: when the player gets 2 blackjacks within 5 rounds, Superluck activates.
    // While active the player's chance to be dealt a natural blackjack increases by 14%.
    // Superluck deactivates when the player loses 3 rounds in a row.
    private boolean superluckActive = false;
    // recent rounds record whether the player had a blackjack in that round (max 5 entries)
    private LinkedList<Boolean> recentRoundBlackjacks = new LinkedList<>();
    // persist window bounds
    private int savedWindowX = Integer.MIN_VALUE;
    private int savedWindowY = Integer.MIN_VALUE;
    private int savedWindowW = Integer.MIN_VALUE;
    private int savedWindowH = Integer.MIN_VALUE;
    private double bankroll;
    private double currentBet;
    private boolean inRound = false;

    // UI components
    private JLabel bankrollLabel = new JLabel();
    // panels that will hold painted card components
    private CardStackPanel dealerCardsPanel = new CardStackPanel();
    private JLabel dealerValueLabel = new JLabel("");
    // dealer info pill container (may be hidden when there's no text)
    private JPanel dealerInfoBox;
    // container for one CardStackPanel per player hand
    private JPanel playerHandsContainer = new JPanel(new FlowLayout(FlowLayout.LEFT, 16, 8));
    // center panel reference so we can update its background when toggling theme
    private JPanel centerPanel;
    // panel that paints a large felt backdrop for the Player area (kept separate so we can repaint on theme changes)
    private JPanel playerFeltPanel;
    private List<CardStackPanel> playerHandPanels = new ArrayList<>();
    private JLabel statusLabel = new JLabel("Welcome to Blackjack!");
    private JTextField betField = new JTextField("10", 6);
    private JButton betButton = new JButton("Place Bet / Deal");
    private JButton hitButton = new JButton("Hit");
    private JButton standButton = new JButton("Stand");
    private JButton doubleButton = new JButton("Double");
    private JButton splitButton = new JButton("Split");
    private JButton newRoundButton = new JButton("Fold");

    private boolean dealerHitsSoft17;
    private boolean showDealerHoleCard = false; // whether to reveal dealer's hole card
    // multi-hand state for splitting
    private List<Hand> playerHands = new ArrayList<>();
    private List<Double> bets = new ArrayList<>();
    private List<Boolean> resolved = new ArrayList<>();
    private int activeHandIndex = 0;
    private double insuranceAmount = 0.0;
    // per-hand settlement/notice messages shown above each hand
    private List<String> handMessages = new ArrayList<>();
    // overlay for big messages (bust / blackjack) - custom painting with fade
    private final OverlayPanel overlay = new OverlayPanel();
    // current overlay alpha (0.0 - 1.0)
    private float overlayAlpha = 0f;
    // When true the overlay will remain visible and won't auto-fade (used for bankrupt modal)
    private boolean overlayLocked = false;
    // debounced sound playback timestamps to avoid duplicate triggering
    private Map<String, Long> lastSoundTime = new HashMap<>();
    // global mute flag for audio
    private boolean audioMuted = false;
    // listeners used to block input when overlay is modal
    private MouseAdapter overlayMouseBlock = null;
    private MouseMotionListener overlayMotionBlock = null;
    private MouseWheelListener overlayWheelBlock = null;
    private KeyAdapter overlayKeyBlock = null;

    public BlackJack(String[] args) {
        super("Blackjack");
    loadConfig();
        bankroll = loadBankroll();
        initUI();
        pack();
        // Ensure the window is large enough on startup so card stacks are fully visible.
        // Use a sensible default size but allow resizing; also set a reasonable minimum.
        // If we have saved bounds from previous sessions, restore them; otherwise use sensible defaults.
        if (savedWindowW > 0 && savedWindowH > 0) {
            setSize(savedWindowW, savedWindowH);
        } else {
            setSize(1000, 700);
        }
        setMinimumSize(new Dimension(800, 600));
        if (savedWindowX != Integer.MIN_VALUE && savedWindowY != Integer.MIN_VALUE) {
            setLocation(savedWindowX, savedWindowY);
        } else {
            setLocationRelativeTo(null);
        }

        // Persist bounds when the window is moved or resized so the user preferences are kept
        addComponentListener(new java.awt.event.ComponentAdapter() {
            @Override public void componentMoved(java.awt.event.ComponentEvent e) { saveWindowBounds(); }
            @Override public void componentResized(java.awt.event.ComponentEvent e) { saveWindowBounds(); }
        });
        // When the window is first opened, ensure bankrupt prompt shows if bankroll is zero
        addWindowListener(new java.awt.event.WindowAdapter() {
            @Override public void windowOpened(java.awt.event.WindowEvent e) {
                if (bankroll <= 0.0) {
                    SwingUtilities.invokeLater(() -> showBankruptOverlay());
                }
            }
        });
        setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);

        // If started with 'play' arg, do nothing else (UI is ready). Otherwise show window.
    }

    /** Play a short synthesized "sad trombone"-like descending slide asynchronously. */
    private void playSadTrombone() {
        // Always use synthesized sound — no WAV/sample path.
        new Thread(() -> {
            try {
                playSadTromboneSynthInternal();
            } catch (Throwable t) {
                System.out.println("Audio: synth sad trombone failed: " + t);
                t.printStackTrace(System.out);
            }
        }, "bj-audio").start();
    }

    /** Play a short cash-register "ka-ching" sound asynchronously. */
    private void playCashRegister() {
        // Always use synthesized sound — no WAV/sample path.
        new Thread(() -> {
            try {
                playCashRegisterSynthInternal();
            } catch (Throwable t) {
                System.out.println("Audio: synth cash-register failed: " + t);
                t.printStackTrace(System.out);
            }
        }, "bj-audio").start();

    }

    // Internal implementations used by both the sample-path fallback and the async synth threads
    private void playSadTromboneSynthInternal() {
        System.out.println("Audio: using synthesized sad trombone");
        final float sampleRate = 44100f;
        final int durationMs = 1200;
        final int totalSamples = (int)((durationMs/1000.0) * sampleRate);
        byte[] buf = new byte[totalSamples * 2]; // 16-bit mono
        // two-stage glide: first 0..700ms from 420Hz -> 220Hz, then 700..1200ms 220Hz -> 120Hz
        for (int i = 0; i < totalSamples; i++) {
            double t = i / sampleRate; // seconds
            double ms = t * 1000.0;
            double freq;
            if (ms < 700) {
                double p = ms / 700.0;
                freq = 420.0 + (220.0 - 420.0) * p; // descend
            } else {
                double p = (ms - 700.0) / 500.0;
                if (p > 1.0) p = 1.0;
                freq = 220.0 + (120.0 - 220.0) * p;
            }
            // simple amplitude envelope: quick attack, slow decay
            double env;
            if (ms < 40) env = ms / 40.0;
            else env = Math.pow(1.0 - (ms / durationMs), 1.2);
            if (env < 0) env = 0;
            double sample = Math.sin(2.0 * Math.PI * freq * t);
            // add a slight harmonic to emulate brass body
            sample += 0.25 * Math.sin(2.0 * Math.PI * (freq * 2.0) * t);
            sample *= 0.6 * env;
            // boost synth level slightly so it's audible on quieter systems
            sample *= 1.4;
            // 16-bit signed PCM little-endian
            int val = (int)Math.round(sample * 32767.0);
            int idx = i * 2;
            buf[idx] = (byte)(val & 0xFF);
            buf[idx+1] = (byte)((val >> 8) & 0xFF);
        }

        AudioFormat fmt = new AudioFormat(sampleRate, 16, 1, true, false);
        try (SourceDataLine line = AudioSystem.getSourceDataLine(fmt)) {
            line.open(fmt);
            line.start();
            int written = 0;
            while (written < buf.length) {
                int toWrite = Math.min(4096, buf.length - written);
                line.write(buf, written, toWrite);
                written += toWrite;
            }
            // allow buffer to drain
            line.drain();
            line.stop();
        } catch (LineUnavailableException e) {
            System.out.println("Audio: synth sad trombone failed (LineUnavailable): " + e);
            e.printStackTrace(System.out);
        }
    }

    private void playCashRegisterSynthInternal() {
        System.out.println("Audio: using synthesized cash-register");
        final float sampleRate = 44100f;
        final int durationMs = 600;
        final int totalSamples = (int)((durationMs/1000.0) * sampleRate);
        byte[] buf = new byte[totalSamples * 2]; // 16-bit mono

        // schedule three quick percussive clicks then a short bell chime
        double[] clickTimes = {0.0, 0.09, 0.18}; // seconds
        for (int i = 0; i < totalSamples; i++) {
            double t = i / sampleRate;
            double ms = t * 1000.0;
            double sample = 0.0;

            // clicks: short high-frequency bursts
            for (double ct : clickTimes) {
                double dt = t - ct;
                if (dt >= 0 && dt < 0.04) {
                    double env = Math.exp(-40.0 * dt); // quick decay
                    sample += env * Math.sin(2 * Math.PI * 1800.0 * (t - ct));
                }
            }

            // bell/chime starting around 0.22s
            if (t > 0.22) {
                double dt = t - 0.22;
                double env = Math.exp(-3.5 * dt);
                // fundamental + harmonic
                sample += env * (0.7 * Math.sin(2 * Math.PI * 880.0 * dt) + 0.4 * Math.sin(2 * Math.PI * 1320.0 * dt));
            }

            // overall gentle envelope
            double overallEnv = 1.0;
            if (ms < 20) overallEnv = ms / 20.0;
            else overallEnv = Math.pow(1.0 - (ms / durationMs), 1.5);
            if (overallEnv < 0) overallEnv = 0;
                sample *= 0.9 * overallEnv;
                // boost synth level slightly so it's audible on quieter systems
                sample *= 1.6;

            int val = (int)Math.round(sample * 32767.0);
            int idx = i * 2;
            buf[idx] = (byte)(val & 0xFF);
            buf[idx+1] = (byte)((val >> 8) & 0xFF);
        }

        AudioFormat fmt = new AudioFormat(sampleRate, 16, 1, true, false);
        try (SourceDataLine line = AudioSystem.getSourceDataLine(fmt)) {
            line.open(fmt);
            line.start();
            int written = 0;
            while (written < buf.length) {
                int toWrite = Math.min(4096, buf.length - written);
                line.write(buf, written, toWrite);
                written += toWrite;
            }
            line.drain();
            line.stop();
        } catch (LineUnavailableException e) {
            System.out.println("Audio: synth cash-register failed (LineUnavailable): " + e);
            e.printStackTrace(System.out);
        }
    }

    // Synthesized error sting for LOSE / FOLD: abrasive short buzz + descending pitch
    private void playLoseSynth() {
        new Thread(() -> {
            System.out.println("Audio: using synthesized lose/fold noise");
            final float sampleRate = 44100f;
            final int durationMs = 520;
            final int totalSamples = (int)((durationMs/1000.0) * sampleRate);
            byte[] buf = new byte[totalSamples * 2];

            for (int i = 0; i < totalSamples; i++) {
                double t = i / sampleRate;
                double ms = t * 1000.0;
                // descending harsh saw-like tone mixed with filtered noise
                double pitch = 900.0 * Math.pow(0.5, ms / (double)durationMs); // descend by ~1 octave
                double tone = 0.0;
                // add a few harmonics to make it buzzy
                tone += 0.7 * Math.sin(2 * Math.PI * pitch * t);
                tone += 0.25 * Math.sin(2 * Math.PI * (pitch * 2.0) * t);
                tone += 0.12 * Math.sin(2 * Math.PI * (pitch * 3.0) * t);
                // quick burst of white-ish noise for a gritty feel
                double noise = (Math.random() * 2.0 - 1.0) * 0.25;
                double env;
                if (ms < 30) env = ms / 30.0; else env = Math.pow(1.0 - (ms / durationMs), 2.2);
                if (env < 0) env = 0;
                double sample = (tone * 0.75 + noise * 0.45) * env;
                // slight boost
                sample *= 1.6;
                int val = (int)Math.round(sample * 32767.0);
                int idx = i * 2;
                buf[idx] = (byte)(val & 0xFF);
                buf[idx+1] = (byte)((val >> 8) & 0xFF);
            }

            AudioFormat fmt = new AudioFormat(sampleRate, 16, 1, true, false);
            try (SourceDataLine line = AudioSystem.getSourceDataLine(fmt)) {
                line.open(fmt);
                line.start();
                int written = 0;
                while (written < buf.length) {
                    int toWrite = Math.min(4096, buf.length - written);
                    line.write(buf, written, toWrite);
                    written += toWrite;
                }
                line.drain();
                line.stop();
            } catch (LineUnavailableException e) {
                System.out.println("Audio: synth lose/fold failed: " + e);
                e.printStackTrace(System.out);
            }
        }, "bj-audio").start();
    }

    // Synthesized neutral 'push' sound: small soft bell/chime
    private void playPushSynth() {
        new Thread(() -> {
            System.out.println("Audio: using synthesized push/push-neutral noise");
            final float sampleRate = 44100f;
            final int durationMs = 420;
            final int totalSamples = (int)((durationMs/1000.0) * sampleRate);
            byte[] buf = new byte[totalSamples * 2];

            for (int i = 0; i < totalSamples; i++) {
                double t = i / sampleRate;
                double ms = t * 1000.0;
                double sample = 0.0;
                if (ms > 40) {
                    double dt = (ms - 40) / 1000.0;
                    double env = Math.exp(-4.5 * dt);
                    sample += env * (0.8 * Math.sin(2 * Math.PI * 760.0 * dt) + 0.4 * Math.sin(2 * Math.PI * 1140.0 * dt));
                } else {
                    sample += (ms / 40.0) * Math.sin(2 * Math.PI * 760.0 * (ms/1000.0));
                }
                // gentle overall envelope
                double overall = 1.0;
                if (ms < 8) overall = ms / 8.0; else overall = Math.pow(1.0 - (ms / durationMs), 1.2);
                if (overall < 0) overall = 0;
                sample *= 0.9 * overall;
                int val = (int)Math.round(sample * 32767.0);
                int idx = i * 2;
                buf[idx] = (byte)(val & 0xFF);
                buf[idx+1] = (byte)((val >> 8) & 0xFF);
            }

            AudioFormat fmt = new AudioFormat(sampleRate, 16, 1, true, false);
            try (SourceDataLine line = AudioSystem.getSourceDataLine(fmt)) {
                line.open(fmt);
                line.start();
                int written = 0;
                while (written < buf.length) {
                    int toWrite = Math.min(4096, buf.length - written);
                    line.write(buf, written, toWrite);
                    written += toWrite;
                }
                line.drain();
                line.stop();
            } catch (LineUnavailableException e) {
                System.out.println("Audio: synth push failed: " + e);
                e.printStackTrace(System.out);
            }
        }, "bj-audio").start();
    }

    // Synthesized 'jackpot' for BLACKJACK: bright bell cluster and short gliss
    private void playBlackjackSynth() {
        new Thread(() -> {
            System.out.println("Audio: using synthesized blackjack/jackpot sound");
            final float sampleRate = 44100f;
            final int durationMs = 1100;
            final int totalSamples = (int)((durationMs/1000.0) * sampleRate);
            byte[] buf = new byte[totalSamples * 2];

            for (int i = 0; i < totalSamples; i++) {
                double t = i / sampleRate;
                double ms = t * 1000.0;
                double sample = 0.0;
                // early bright cluster (0..250ms)
                if (ms < 250) {
                    double env = Math.pow(ms / 250.0, 0.8);
                    // three bell partials slightly detuned
                    sample += env * (0.6 * Math.sin(2*Math.PI*880.0*t) + 0.45 * Math.sin(2*Math.PI*924.0*t) + 0.3 * Math.sin(2*Math.PI*988.0*t));
                }
                // melodic gliss starting around 260ms up to 900ms
                if (ms > 260) {
                    double dt = (ms - 260) / 640.0; if (dt > 1.0) dt = 1.0;
                    double freq = 660.0 + 660.0 * dt; // glide 660 -> 1320
                    double env = Math.exp(-3.2 * (ms - 260) / 1000.0);
                    sample += env * (0.65 * Math.sin(2*Math.PI*freq*t) + 0.35 * Math.sin(2*Math.PI*(freq*1.5)*t));
                }
                // soft ringing tail
                double tailEnv = Math.pow(1.0 - (ms / durationMs), 1.4);
                if (tailEnv < 0) tailEnv = 0;
                sample *= tailEnv;

                int val = (int)Math.round(sample * 32767.0 * 1.1);
                int idx = i * 2;
                buf[idx] = (byte)(val & 0xFF);
                buf[idx+1] = (byte)((val >> 8) & 0xFF);
            }

            AudioFormat fmt = new AudioFormat(sampleRate, 16, 1, true, false);
            try (SourceDataLine line = AudioSystem.getSourceDataLine(fmt)) {
                line.open(fmt);
                line.start();
                int written = 0;
                while (written < buf.length) {
                    int toWrite = Math.min(4096, buf.length - written);
                    line.write(buf, written, toWrite);
                    written += toWrite;
                }
                line.drain();
                line.stop();
            } catch (LineUnavailableException e) {
                System.out.println("Audio: synth blackjack failed: " + e);
                e.printStackTrace(System.out);
            }
        }, "bj-audio").start();
    }

    /** Short per-card movement sound (deal/hit/split/double). Very brief click/attack. */
    private void playCardMoveSynth() {
        if (audioMuted) return;
        new Thread(() -> {
            try {
                final float sampleRate = 44100f;
                final int durationMs = 120;
                final int totalSamples = (int)((durationMs/1000.0) * sampleRate);
                byte[] buf = new byte[totalSamples * 2];

                for (int i = 0; i < totalSamples; i++) {
                    double t = i / sampleRate;
                    double ms = t * 1000.0;
                    // percussive click: high-frequency burst with fast decay
                    double sample = 0.0;
                    // short burst at start
                    if (ms < 30) {
                        double env = Math.exp(-50.0 * (ms/1000.0));
                        sample += env * Math.sin(2*Math.PI*2200.0*t) * 0.9;
                        sample += env * 0.35 * Math.sin(2*Math.PI*3300.0*t);
                    }
                    // gentle metallic tail
                    if (ms > 20) {
                        double dt = (ms - 20) / 1000.0;
                        sample += Math.exp(-6.0 * dt) * 0.25 * Math.sin(2*Math.PI*880.0*t);
                    }
                    // slight noise component for realism
                    sample += (Math.random() * 2.0 - 1.0) * 0.02;
                    // overall envelope
                    double overall = 1.0;
                    if (ms < 6) overall = ms/6.0; else overall = Math.pow(1.0 - (ms/durationMs), 1.2);
                    if (overall < 0) overall = 0;
                    sample *= 1.4 * overall;

                    int val = (int)Math.round(sample * 32767.0);
                    int idx = i * 2;
                    buf[idx] = (byte)(val & 0xFF);
                    buf[idx+1] = (byte)((val >> 8) & 0xFF);
                }

                AudioFormat fmt = new AudioFormat(sampleRate, 16, 1, true, false);
                try (SourceDataLine line = AudioSystem.getSourceDataLine(fmt)) {
                    line.open(fmt);
                    line.start();
                    int written = 0;
                    while (written < buf.length) {
                        int toWrite = Math.min(2048, buf.length - written);
                        line.write(buf, written, toWrite);
                        written += toWrite;
                    }
                    line.drain();
                    line.stop();
                } catch (LineUnavailableException e) {
                    // ignore
                }
            } catch (Throwable t) {
                // swallow any synth exceptions
            }
        }, "bj-audio-move").start();
    }

    // Play a sound action but prevent replay within a short threshold to avoid duplicates
    private void playSoundDebounced(String key, Runnable playAction) {
        // respect global mute
        if (audioMuted) return;

        final long now = System.currentTimeMillis();
        final long thresholdMs = 500; // ignore repeats within 500ms
        Long last = lastSoundTime.get(key);
        if (last != null && (now - last) < thresholdMs) {
            // skip duplicate
            return;
        }
        lastSoundTime.put(key, now);
        try { playAction.run(); } catch (Throwable t) { /* swallow audio errors */ }
    }

    // WAV/sample generation removed — using synthesized audio only.

    // Save current window bounds to fields and persist to config
    private void saveWindowBounds() {
        // only save when frame has been laid out
        if (!isShowing()) return;
        Rectangle b = getBounds();
        savedWindowX = b.x; savedWindowY = b.y; savedWindowW = b.width; savedWindowH = b.height;
        saveConfig();
    }

    // Apply the current theme colors to UI components. Call after toggling NIGHT_MODE.
    private void applyTheme() {
        // Update top labels
        if (NIGHT_MODE) {
            bankrollLabel.setForeground(Color.LIGHT_GRAY);
            statusLabel.setForeground(Color.LIGHT_GRAY);
        } else {
            bankrollLabel.setForeground(Color.BLACK);
            statusLabel.setForeground(Color.BLACK);
        }

        // Dealer/player value labels should be white in night mode for visibility
        if (dealerValueLabel != null) dealerValueLabel.setForeground(NIGHT_MODE ? Color.WHITE : Color.BLACK);

        // Update titled borders if present
        if (dealerTb != null) {
            dealerTb.setBorder(BorderFactory.createLineBorder(NIGHT_MODE ? new Color(40,40,40) : Color.BLACK));
            // use a visible light title color in night mode so the title reads on a dark background
            dealerTb.setTitleColor(NIGHT_MODE ? Color.LIGHT_GRAY : Color.BLACK);
        }
        if (playerTb != null) {
            playerTb.setBorder(BorderFactory.createLineBorder(NIGHT_MODE ? new Color(40,40,40) : Color.BLACK));
            // use a visible light title color in night mode so the title reads on a dark background
            playerTb.setTitleColor(NIGHT_MODE ? Color.LIGHT_GRAY : Color.BLACK);
        }

        // Update menu bar
        if (menuBar != null) {
            menuBar.setBorder(BorderFactory.createLineBorder(NIGHT_MODE ? new Color(40,40,40) : Color.BLACK));
            menuBar.setBackground(NIGHT_MODE ? new Color(30,30,30) : UIManager.getColor("Panel.background"));
            for (int i = 0; i < menuBar.getMenuCount(); i++) {
                JMenu m = menuBar.getMenu(i);
                if (m != null) m.setForeground(NIGHT_MODE ? Color.WHITE : Color.BLACK);
                for (int j = 0; m != null && j < m.getItemCount(); j++) {
                    JMenuItem it = m.getItem(j);
                    if (it != null) { it.setForeground(NIGHT_MODE ? Color.WHITE : Color.BLACK); it.setBackground(NIGHT_MODE ? new Color(30,30,30) : UIManager.getColor("Panel.background")); it.setOpaque(NIGHT_MODE); }
                }
            }
        }

        // Update existing per-hand info boxes (they are created in updateLabels()).
        if (playerHandsContainer != null) {
            for (Component comp : playerHandsContainer.getComponents()) {
                if (comp instanceof JPanel) {
                    Component[] children = ((JPanel)comp).getComponents();
                    for (Component ch : children) {
                        // our handBox structure: north = infoBox (JPanel), center = CardStackPanel
                        if (ch instanceof JPanel) {
                            JPanel infoBox = (JPanel) ch;
                            // set translucent rounded-rect background color
                            infoBox.setBackground(NIGHT_MODE ? new Color(255,255,255,160) : new Color(0,0,0,120));
                            infoBox.setOpaque(true);
                            // update label text color inside
                            for (Component sub : infoBox.getComponents()) {
                                if (sub instanceof JLabel) {
                                    // Pill text: black in night mode (on light translucent pill), white in light mode (on dark translucent pill)
                                    ((JLabel)sub).setForeground(NIGHT_MODE ? Color.BLACK : Color.WHITE);
                                }
                            }
                        }
                    }
                }
            }
        }

        // Update dealer info pill (if present) to match the theme
        if (dealerValueLabel != null && dealerValueLabel.getParent() instanceof JPanel) {
            JPanel dInfo = (JPanel) dealerValueLabel.getParent();
            dInfo.setBackground(NIGHT_MODE ? new Color(255,255,255,160) : new Color(0,0,0,150));
            // Keep the custom-painted dealer pill non-opaque so we only draw the rounded background
            dInfo.setOpaque(false);
            for (Component sub : dInfo.getComponents()) {
                if (sub instanceof JLabel) ((JLabel)sub).setForeground(NIGHT_MODE ? Color.BLACK : Color.WHITE);
            }
        }

        // Ensure the player felt area repaints to reflect theme changes
        if (playerFeltPanel != null) playerFeltPanel.repaint();

        // Apply menu UI defaults to ensure LAFs don't override our colors
        applyMenuColors();

        // Set application-wide fonts to Courier New to satisfy user's request.
        // Use the current default sizes where possible so layout doesn't change dramatically.
        try {
            Font base = new Font("Courier New", Font.PLAIN, 12);
            UIManager.put("Label.font", base);
            UIManager.put("Button.font", base);
            UIManager.put("Menu.font", base.deriveFont(Font.PLAIN, 12f));
            UIManager.put("MenuItem.font", base.deriveFont(Font.PLAIN, 12f));
            UIManager.put("CheckBoxMenuItem.font", base.deriveFont(Font.PLAIN, 12f));
            UIManager.put("TextField.font", base);
            UIManager.put("TitledBorder.font", base.deriveFont(Font.BOLD, 13f));
            UIManager.put("ComboBox.font", base);
            UIManager.put("Table.font", base);

            // Apply to already-created components explicitly so the change is immediate
            bankrollLabel.setFont(base.deriveFont(Font.BOLD, 14f));
            // Make the top status label look like a title — larger and bold so "Welcome to Blackjack!" stands out.
            statusLabel.setFont(base.deriveFont(Font.BOLD, 20f));
            if (dealerValueLabel != null) dealerValueLabel.setFont(base.deriveFont(Font.PLAIN, 12f));
            betField.setFont(base);
            betButton.setFont(base);
            hitButton.setFont(base);
            standButton.setFont(base);
            doubleButton.setFont(base);
            splitButton.setFont(base);
            newRoundButton.setFont(base);
            if (menuBar != null) {
                menuBar.setFont(base);
                for (int i = 0; i < menuBar.getMenuCount(); i++) {
                    JMenu m = menuBar.getMenu(i);
                    if (m != null) m.setFont(base);
                }
            }
        } catch (Throwable t) {
            // If font not available or any error occurs, ignore and continue with defaults
        }

        // Keep center transparent so the main table felt shows through both House and Player areas
        if (centerPanel != null) {
            centerPanel.setOpaque(false);
        }

        // regenerate felt texture (already done by caller but ensure painted components use it)
        FELT_TEXTURE = createFeltTexture();

        // Trigger repaints for the major panels
        SwingUtilities.invokeLater(() -> {
            getContentPane().repaint();
            if (overlay != null) overlay.repaint();
            dealerCardsPanel.revalidate(); dealerCardsPanel.repaint();
            playerHandsContainer.revalidate(); playerHandsContainer.repaint();
        });
    }

    // Ensure menu UI defaults are set so menu text is visible in Night Mode across Look & Feels.
    private void applyMenuColors() {
        Color fg = NIGHT_MODE ? Color.WHITE : Color.BLACK;
        Color bg = NIGHT_MODE ? new Color(30,30,30) : UIManager.getColor("Panel.background");
        UIManager.put("Menu.foreground", fg);
        UIManager.put("MenuItem.foreground", fg);
        UIManager.put("CheckBoxMenuItem.foreground", fg);
        UIManager.put("PopupMenu.background", bg);
        UIManager.put("Menu.background", bg);
        UIManager.put("MenuItem.background", bg);
        UIManager.put("CheckBoxMenuItem.background", bg);

        if (menuBar != null) {
            menuBar.setBackground(bg);
            for (int i = 0; i < menuBar.getMenuCount(); i++) {
                JMenu m = menuBar.getMenu(i);
                if (m != null) {
                    m.setForeground(fg);
                    m.setBackground(bg);
                    javax.swing.JPopupMenu pm = m.getPopupMenu();
                    if (pm != null) { pm.setBackground(bg); pm.setOpaque(true); }
                    for (int j = 0; j < m.getItemCount(); j++) {
                        JMenuItem it = m.getItem(j);
                        if (it != null) { it.setForeground(fg); it.setBackground(bg); it.setOpaque(true); }
                    }
                }
            }
        }
    }

    private void initUI() {
        // ensure menu UI defaults are set early so LAF may honor them when building the menu
        applyMenuColors();
        // use a custom felt-textured content pane so the whole UI looks like a blackjack table
        setContentPane(new FeltPanel());
        getContentPane().setLayout(new BorderLayout(8, 8));

        // Top: bankroll and status
    JPanel top = new JPanel(new BorderLayout());
    top.setOpaque(false);
        bankrollLabel.setText("Credit: $" + String.format("%.2f", bankroll));
        // night mode: light text on dark background
        if (NIGHT_MODE) {
            bankrollLabel.setForeground(Color.LIGHT_GRAY);
            statusLabel.setForeground(Color.LIGHT_GRAY);
        }
        // center the status label so the welcome text reads like a title
        statusLabel.setHorizontalAlignment(SwingConstants.CENTER);
        top.add(bankrollLabel, BorderLayout.EAST);
        top.add(statusLabel, BorderLayout.CENTER);
        add(top, BorderLayout.NORTH);

    // Center: dealer and player panels
        JPanel center = new JPanel(new GridLayout(2, 1));
        centerPanel = center; // keep a reference so we can change its background when Night Mode toggles
        // Make the center panel transparent so the main felt content pane shows through
        center.setOpaque(false);
    JPanel dealerPanel = new JPanel(new BorderLayout());
    dealerPanel.setOpaque(false);
    dealerTb = BorderFactory.createTitledBorder(BorderFactory.createLineBorder(NIGHT_MODE ? new Color(40,40,40) : Color.BLACK), "House");
    // title should be visible in night mode (light gray)
    dealerTb.setTitleColor(NIGHT_MODE ? Color.LIGHT_GRAY : Color.BLACK);
    dealerPanel.setBorder(dealerTb);
    dealerPanel.add(dealerCardsPanel, BorderLayout.CENTER);
    // ensure dealer value label is visible in night mode
    dealerValueLabel.setForeground(NIGHT_MODE ? Color.WHITE : Color.BLACK);
    // Put the dealer value inside a translucent rounded info pill that exactly matches the player's pill
    dealerInfoBox = new JPanel(new BorderLayout()) {
        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                // better anti-aliasing and stroke control for crisper rounded corners
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
                g2.setComposite(AlphaComposite.SrcOver);
                Color bg = getBackground();
                g2.setColor(bg);
                int arc = 16; // same arc as player info pill
                java.awt.geom.RoundRectangle2D rr = new java.awt.geom.RoundRectangle2D.Float(0, 0, getWidth(), getHeight(), arc, arc);
                g2.fill(rr);
                // clip children drawing to the rounded rect to avoid rectangular painting
                Shape oldClip = g2.getClip();
                g2.setClip(rr);
                // paint children directly (avoid super.paintComponent which may fill a rectangular background)
                super.paintChildren(g2);
                g2.setClip(oldClip);
            } finally { g2.dispose(); }
        }
    };
    // same padding as player info pill but slightly larger vertically so rounding isn't clipped
    dealerInfoBox.setOpaque(false);
    dealerInfoBox.setBorder(BorderFactory.createEmptyBorder(6,12,6,12));
    // match player's font/weight
    dealerValueLabel.setHorizontalAlignment(SwingConstants.CENTER);
    // Match the player's info label font exactly (derive from UI label font) and bump size slightly for a pixel-closer match
    Font baseLabel = UIManager.getFont("Label.font");
    if (baseLabel == null) baseLabel = dealerValueLabel.getFont();
    dealerValueLabel.setFont(baseLabel.deriveFont(Font.BOLD, Math.max(12f, baseLabel.getSize2D() + 1f)));
    dealerValueLabel.setOpaque(false);
    // match pill opacity/colors exactly
    // Slightly darker pill alpha for better visual match with player pill
    dealerInfoBox.setBackground(NIGHT_MODE ? new Color(255,255,255,160) : new Color(0,0,0,150));
    dealerInfoBox.add(dealerValueLabel, BorderLayout.CENTER);
    // Place the info pill inside a small FlowLayout holder with the same gaps as player container so sizing matches
    JPanel dealerInfoHolder = new JPanel(new FlowLayout(FlowLayout.LEFT, 16, 10));
    dealerInfoHolder.setOpaque(false);
    dealerInfoHolder.add(dealerInfoBox);
    dealerPanel.add(dealerInfoHolder, BorderLayout.SOUTH);
    center.add(dealerPanel);

    // playerPanel variable was redundant; player felt panel is used instead
    // Use a dedicated felt-painted panel for the Player area so it matches the House backdrop.
    playerFeltPanel = new JPanel(new BorderLayout()) {
        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                if (FELT_TEXTURE != null) {
                    g2.setPaint(FELT_TEXTURE);
                    int arc = 12;
                    g2.fillRoundRect(0, 0, getWidth(), getHeight(), arc, arc);
                } else {
                    Color base = NIGHT_MODE ? new Color(150,15,25) : new Color(8, 120, 40);
                    g2.setColor(base);
                    g2.fillRect(0,0,getWidth(),getHeight());
                }
            } finally { g2.dispose(); }
        }
    };
    playerFeltPanel.setOpaque(false);
    playerTb = BorderFactory.createTitledBorder(BorderFactory.createLineBorder(NIGHT_MODE ? new Color(40,40,40) : Color.BLACK), "Player");
    // title should be visible in night mode (light gray)
    playerTb.setTitleColor(NIGHT_MODE ? Color.LIGHT_GRAY : Color.BLACK);
    playerFeltPanel.setBorder(playerTb);
    // make the player hands container transparent so the felt background shows like the House area
    playerHandsContainer.setOpaque(false);
    playerFeltPanel.add(playerHandsContainer, BorderLayout.CENTER);
    center.add(playerFeltPanel);
        add(center, BorderLayout.CENTER);

        // Bottom: controls
    JPanel controls = new JPanel(new FlowLayout(FlowLayout.LEFT));
    controls.setOpaque(false);
        controls.add(new JLabel("Bet:"));
        controls.add(betField);
        controls.add(betButton);
        controls.add(hitButton);
        controls.add(standButton);
        controls.add(splitButton);
        controls.add(doubleButton);
        controls.add(newRoundButton);
        add(controls, BorderLayout.SOUTH);

        // Disable action buttons until bet placed
        hitButton.setEnabled(false);
        standButton.setEnabled(false);
        doubleButton.setEnabled(false);
        splitButton.setEnabled(false);

        // Listeners
    betButton.addActionListener(e -> onPlaceBet());
    hitButton.addActionListener(e -> onHit());
    standButton.addActionListener(e -> onStand());
    doubleButton.addActionListener(e -> onDouble());
    splitButton.addActionListener(e -> onSplit());
    newRoundButton.addActionListener(e -> onFold());

        // Menu with settings
    menuBar = new JMenuBar();
    menuBar.setBorder(BorderFactory.createLineBorder(NIGHT_MODE ? new Color(40,40,40) : Color.BLACK));
    if (NIGHT_MODE) menuBar.setBackground(new Color(30,30,30));
        JMenu menu = new JMenu("Menu");
    // Use a checkbox menu item that reads "House Stays On Hard 17".
    // When checked: house stays on hard 17 (i.e., dealerHitsSoft17 == false)
    JCheckBoxMenuItem houseStayItem = new JCheckBoxMenuItem("House Stays On Hard 17", !dealerHitsSoft17);
    if (NIGHT_MODE) {
        menu.setForeground(Color.WHITE);
        menu.setBackground(new Color(30,30,30));
        menu.getPopupMenu().setBackground(new Color(30,30,30));
        houseStayItem.setForeground(Color.WHITE);
        houseStayItem.setBackground(new Color(30,30,30));
        houseStayItem.setOpaque(true);
    }
    houseStayItem.addActionListener(e -> {
        boolean staysOnHard17 = houseStayItem.isSelected();
        // house stays on hard 17 -> dealerHitsSoft17 should be false
        dealerHitsSoft17 = !staysOnHard17;
        saveConfig();
    });
    menu.add(houseStayItem);

    // Night mode toggle item
    JCheckBoxMenuItem nightModeItem = new JCheckBoxMenuItem("Night Mode", NIGHT_MODE);
    nightModeItem.addActionListener(e -> {
        NIGHT_MODE = nightModeItem.isSelected();
        // regenerate texture and apply colors
        FELT_TEXTURE = createFeltTexture();
        applyTheme();
        // persist the night mode selection immediately so it survives restarts
        saveConfig();
    });
    if (NIGHT_MODE) {
        nightModeItem.setForeground(Color.WHITE);
        nightModeItem.setBackground(new Color(30,30,30));
        nightModeItem.setOpaque(true);
    }
    // place the Night Mode toggle immediately under the settings item (no separator)
    menu.add(nightModeItem);

    // Mute toggle for audio SFX
    JCheckBoxMenuItem muteItem = new JCheckBoxMenuItem("Mute", audioMuted);
    muteItem.addActionListener(e -> {
        audioMuted = muteItem.isSelected();
        saveConfig();
    });
    if (NIGHT_MODE) {
        muteItem.setForeground(Color.WHITE);
        muteItem.setBackground(new Color(30,30,30));
        muteItem.setOpaque(true);
    }
    menu.add(muteItem);

    // Ensure the popup is tall enough to show both items on LAFs that compute a compact height
    javax.swing.JPopupMenu popup = menu.getPopupMenu();
    Dimension pd = popup.getPreferredSize();
    // add roughly one item-height so the Night Mode checkbox isn't clipped
    popup.setPreferredSize(new Dimension(Math.max(pd.width, 320), pd.height + 28));

    menuBar.add(menu);
    setJMenuBar(menuBar);
        // setup overlay (full-size panel on top). Start hidden.
    overlay.setVisible(false);
    getLayeredPane().add(overlay, JLayeredPane.POPUP_LAYER);
            // Ensure the UI visuals reflect any persisted NIGHT_MODE selection
            // (loadConfig() runs before initUI), so apply theme now to sync menu checkbox and colors.
            applyTheme();
    }

    private void onPlaceBet() {
        if (inRound) return;
        String t = betField.getText().trim();
        double b;
        try {
            b = Double.parseDouble(t);
        } catch (NumberFormatException ex) {
            statusLabel.setText("Enter a valid bet.");
            return;
        }
        if (b <= 0) { statusLabel.setText("Bet must be positive."); return; }
        if (b > bankroll) { statusLabel.setText("Bankrupt! No credit remaining!"); return; }

        currentBet = b;
    bankroll -= currentBet; // reserve
    bankrollLabel.setText(String.format("Credit: $%.2f", bankroll));

        // Setup deck and hands
        deck = new Deck(); deck.shuffle();
        player = new Hand(); dealer = new Hand();
        player.addCard(deck.deal()); dealer.addCard(deck.deal());
        player.addCard(deck.deal()); dealer.addCard(deck.deal());

        // Bad-luck protection: if the player has lost 3 or more rounds in a row,
        // increase the player's chance to receive a natural blackjack on the initial deal
        // by 0.5% for every loss after 3.
        double extraChance = 0.0;
        if (consecutiveLosses >= 3) {
            // 0.5% per loss after 3, capped at 3.5% maximum
            extraChance = Math.min(0.035, (consecutiveLosses - 3) * 0.005);
        }
        // Superluck bonus: while superluckActive, increase blackjack chance by 14%
        if (superluckActive) {
            extraChance += 0.14;
        }
        if (extraChance > 0.0 && !player.isBlackjack()) {
            double r = Math.random();
            if (r < extraChance) {
                // Attempt to convert the player's initial two cards into an Ace + 10-value
                // by taking those from the remaining deck. If we can't find suitable cards,
                // leave the deal as-is.
                Card ace = deck.removeCardByRank("A");
                Card ten = deck.removeAnyTenValue();
                if (ace != null && ten != null) {
                    // put whatever was dealt back into the deck (simply re-add them)
                    // then replace with the constructed blackjack. This is a simple approach
                    // that keeps the deck size consistent.
                    // Note: we remove player's current cards and add the new ones.
                    player.getCards().clear();
                    player.addCard(ace);
                    player.addCard(ten);
                } else {
                    // If we couldn't assemble a blackjack, return any removed card back to deck
                    if (ace != null) deck.cards.add(ace);
                    if (ten != null) deck.cards.add(ten);
                }
            }
        }

    // Dealer shows only one card until player stands
    showDealerHoleCard = false;

    // initialize multi-hand state
    playerHands.clear(); bets.clear(); resolved.clear(); handMessages.clear();
    playerHands.add(player); bets.add(currentBet); resolved.add(false); handMessages.add(""); activeHandIndex = 0; insuranceAmount = 0.0;
    playerHandsContainer.removeAll(); playerHandPanels.clear();
    CardStackPanel psp = new CardStackPanel(); playerHandPanels.add(psp); playerHandsContainer.add(psp);

    // Offer insurance if dealer shows an Ace
    if (dealer.getCards().get(0) != null && "A".equals(dealer.getCards().get(0).rank)) {
        double defaultIns = Math.min(10.0, Math.min(currentBet / 2.0, bankroll));
        String ins = JOptionPane.showInputDialog(this, "House shows an Ace. Enter insurance amount (or leave empty to take default $" + String.format("%.2f", defaultIns) + "):", String.format("%.2f", defaultIns));
        if (ins != null && !ins.trim().isEmpty()) {
            try {
                double ia = Double.parseDouble(ins.trim());
                if (ia > 0 && ia <= currentBet/2.0 && ia <= bankroll) {
                    insuranceAmount = ia; bankroll -= ia;
                }
            } catch (NumberFormatException ex) { /* ignore, no insurance */ }
        } else {
            if (defaultIns > 0 && defaultIns <= bankroll) { insuranceAmount = defaultIns; bankroll -= defaultIns; }
        }
    }

        inRound = true;
        hitButton.setEnabled(true); standButton.setEnabled(true);
    doubleButton.setEnabled(player.size() == 2 && currentBet <= bankroll);
    splitButton.setEnabled(player.size() == 2 && player.canSplit() && currentBet <= bankroll);
        betButton.setEnabled(false);
        betField.setEnabled(false);

        updateLabels();
        statusLabel.setText("Dealing...");

        // Animate the initial deal (player, dealer, player, dealer). After animation completes
        // reveal the final card views and then check for immediate blackjack.
        animateInitialDeal(() -> {
            statusLabel.setText("Round started. Your move.");
            if (player.isBlackjack() || dealer.isBlackjack()) resolveImmediateBlackjack();
        });
    }

    /** Animate the initial 4-card deal from a deck origin into the card slots. */
    private void animateInitialDeal(Runnable onComplete) {
        // Ensure UI is laid out and components exist
        SwingUtilities.invokeLater(() -> {
            // Compute deck origin in layered pane coordinates (use dealerCardsPanel origin)
            Point deckOrigin = SwingUtilities.convertPoint(dealerCardsPanel, new Point(0,0), getLayeredPane());
            // Slight offset so cards appear stacked slightly inset
            deckOrigin.translate(8, 6);

            // Build ordered list of targets: player0 card0, dealer card0, player0 card1, dealer card1
            java.util.List<Component> targets = new ArrayList<>();
            CardStackPanel playerPanel = playerHandPanels.isEmpty() ? null : playerHandPanels.get(0);
            // gather player components
            if (playerPanel != null) {
                for (int i = 0; i < playerPanel.getComponentCount(); i++) targets.add(playerPanel.getComponent(i));
            }
            // dealer components
            for (int i = 0; i < dealerCardsPanel.getComponentCount(); i++) targets.add(dealerCardsPanel.getComponent(i));

            // We expect at least 4 components (player card0, player card1, dealer card0, dealer card1) but layout may differ.
            // Build a precise sequence: player0(0), dealer(0), player0(1), dealer(1) if available; fall back to linear order.
            java.util.List<Component> sequence = new ArrayList<>();
            try {
                Component p0c0 = (playerPanel != null && playerPanel.getComponentCount() > 0) ? playerPanel.getComponent(0) : null;
                Component d0 = (dealerCardsPanel.getComponentCount() > 0) ? dealerCardsPanel.getComponent(0) : null;
                Component p0c1 = (playerPanel != null && playerPanel.getComponentCount() > 1) ? playerPanel.getComponent(1) : null;
                Component d1 = (dealerCardsPanel.getComponentCount() > 1) ? dealerCardsPanel.getComponent(1) : null;
                if (p0c0 != null) sequence.add(p0c0);
                if (d0 != null) sequence.add(d0);
                if (p0c1 != null) sequence.add(p0c1);
                if (d1 != null) sequence.add(d1);
            } catch (Exception ex) { sequence.addAll(targets); }

            if (sequence.isEmpty()) { if (onComplete != null) onComplete.run(); return; }

            // Hide final targets until animated
            for (Component c : sequence) c.setVisible(false);

            JLayeredPane lp = getLayeredPane();
            final int perCardDelay = 140;
            final int duration = 420;
            final java.util.concurrent.atomic.AtomicInteger remaining = new java.util.concurrent.atomic.AtomicInteger(sequence.size());

            for (int i = 0; i < sequence.size(); i++) {
                final int idx = i;
                javax.swing.Timer starter = new javax.swing.Timer(idx * perCardDelay, ev -> {
                    ((javax.swing.Timer)ev.getSource()).stop();
                    // play per-card movement SFX for visual dealing
                    playCardMoveSynth();
                    Component target = sequence.get(idx);
                    // compute target bounds in layered pane coords
                    Rectangle targetBounds = SwingUtilities.convertRectangle(target.getParent(), target.getBounds(), lp);
                    // create a temporary CardView using the card data from target if possible
                    final CardView[] tempHolder = new CardView[1];
                    Card card = null; boolean face = true;
                    if (target instanceof CardView) {
                        CardView tv = (CardView) target;
                        card = tv.card; face = tv.faceUp;
                    } else {
                        // fallback: render back of card
                        face = false;
                    }
                    if (card == null) tempHolder[0] = new CardView(new Card("?","?"), false);
                    else tempHolder[0] = new CardView(card, face);

                    final CardView temp = tempHolder[0];
                    temp.setBounds(deckOrigin.x, deckOrigin.y, temp.getPreferredSize().width, temp.getPreferredSize().height);
                    lp.add(temp, JLayeredPane.DRAG_LAYER);
                    lp.revalidate(); lp.repaint();

                    // animate position and slight scaling for visual polish
                    final long start = System.currentTimeMillis();
                    final long dur = duration;
                    final Rectangle from = temp.getBounds();
                    Timer anim = new Timer(20, null);
                    anim.addActionListener(ae -> {
                        long now = System.currentTimeMillis();
                        float t = Math.min(1f, (now - start) / (float)dur);
                        // ease-out cubic
                        float e = (float)(1 - Math.pow(1 - t, 3));
                        int nx = from.x + Math.round((targetBounds.x - from.x) * e);
                        int ny = from.y + Math.round((targetBounds.y - from.y) * e);
                        int nw = from.width + Math.round((targetBounds.width - from.width) * e);
                        int nh = from.height + Math.round((targetBounds.height - from.height) * e);
                        temp.setBounds(nx, ny, nw, nh);
                        lp.repaint(temp.getBounds());
                        if (t >= 1f) {
                            anim.stop();
                            lp.remove(temp);
                            // reveal final target
                            target.setVisible(true);
                            lp.revalidate(); lp.repaint();
                            if (remaining.decrementAndGet() == 0) {
                                if (onComplete != null) onComplete.run();
                            }
                        }
                    });
                    anim.setInitialDelay(0);
                    anim.start();
                });
                starter.setRepeats(false);
                starter.start();
            }
        });
    }

    /** Animate a single card moving from deckOrigin (layered pane coords) to target Component.
     *  If card is null the temporary will be drawn face-down. Calls onDone on the EDT when finished. */
    private void animateDealToComponent(JLayeredPane lp, Point deckOrigin, Component target, Card card, boolean face, int duration, Runnable onDone) {
        final CardView temp = (card == null) ? new CardView(new Card("?","?"), false) : new CardView(card, face);
        // play movement SFX for this animated card
        playCardMoveSynth();
        temp.setBounds(deckOrigin.x, deckOrigin.y, temp.getPreferredSize().width, temp.getPreferredSize().height);
        lp.add(temp, JLayeredPane.DRAG_LAYER);
        lp.revalidate(); lp.repaint();
        Rectangle targetBounds = SwingUtilities.convertRectangle(target.getParent(), target.getBounds(), lp);
        final long start = System.currentTimeMillis();
        final long dur = duration;
        final Rectangle from = temp.getBounds();
        Timer anim = new Timer(20, null);
        anim.addActionListener(ae -> {
            long now = System.currentTimeMillis();
            float t = Math.min(1f, (now - start) / (float)dur);
            float e = (float)(1 - Math.pow(1 - t, 3));
            int nx = from.x + Math.round((targetBounds.x - from.x) * e);
            int ny = from.y + Math.round((targetBounds.y - from.y) * e);
            int nw = from.width + Math.round((targetBounds.width - from.width) * e);
            int nh = from.height + Math.round((targetBounds.height - from.height) * e);
            temp.setBounds(nx, ny, nw, nh);
            lp.repaint(temp.getBounds());
            if (t >= 1f) {
                anim.stop();
                lp.remove(temp);
                target.setVisible(true);
                lp.revalidate(); lp.repaint();
                if (onDone != null) SwingUtilities.invokeLater(onDone);
            }
        });
        anim.setInitialDelay(0);
        anim.start();
    }

    private void resolveImmediateBlackjack() {
        // reveal dealer hole card when resolving blackjack
        showDealerHoleCard = true;
        updateLabels();
    StringBuilder sb = new StringBuilder();
    // show dealer ranks without suit glyphs in status messages (avoid unicode suits clutter)
    sb.append("Dealer: ").append(handRanks(dealer)).append("  (").append(dealer.getValue()).append(")\n");
    Hand p0 = !playerHands.isEmpty() ? playerHands.get(0) : player;
        if (p0.isBlackjack() && !dealer.isBlackjack()) {
            double payout = bets.get(0) * 2.5; // return stake + 1.5x
            bankroll += payout;
            sb.append("Blackjack! You win $").append(String.format("%.2f", (payout - bets.get(0))));
            // Show BLACKJACK overlay for a natural blackjack (flashing)
            showOverlay("BLACKJACK!", new Color(8, 120, 40), Color.WHITE, 1600);
        } else if (!p0.isBlackjack() && dealer.isBlackjack()) {
            sb.append("House has Blackjack. You lose.");
            showOverlay("LOSE", new Color(0,0,0), Color.RED, 1600);
            // bet already taken
        } else {
            sb.append("Both have Blackjack. Push.");
            bankroll += bets.get(0); // return stake
        }
        statusLabel.setText(sb.toString());
        endRound();
    }

    // Return a comma-separated list of card ranks for a hand, omitting suit symbols.
    private String handRanks(Hand h) {
        if (h == null || h.getCards().isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < h.getCards().size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(h.getCards().get(i).rank);
        }
        return sb.toString();
    }

    private void onHit() {
        if (!inRound) return;
        Hand active = playerHands.get(activeHandIndex);
        Card c = deck.deal();
        active.addCard(c);
        updateLabels();
        // animate the new card into view, then perform post-hit logic
        CardStackPanel psp = playerHandPanels.get(activeHandIndex);
        Component target = psp.getComponent(psp.getComponentCount() - 1);
        target.setVisible(false);
        Point deckOrigin = SwingUtilities.convertPoint(dealerCardsPanel, new Point(0, 0), getLayeredPane());
        animateDealToComponent(getLayeredPane(), deckOrigin, target, c, true, 360, () -> {
            // after animation: run the original hit resolution logic
            if (active.getValue() == 21) {
                double b = bets.get(activeHandIndex);
                bankroll += b * 2; // return stake + winnings (1:1)
                resolved.set(activeHandIndex, true);
                showOverlay("WIN", new Color(8, 120, 40), Color.WHITE, 1600);
                statusLabel.setText("Hand " + (activeHandIndex+1) + " reached 21! You win $" + String.format("%.2f", (b)) + ".");
                updateLabels();
                if (!advanceActiveHand()) endRound();
                return;
            }
            if (active.getValue() > 21) {
                resolved.set(activeHandIndex, true);
                double b = bets.get(activeHandIndex);
                String msg = "Busted. Lost $" + String.format("%.2f", b);
                // record per-hand message now so settleBets doesn't re-show the overlay
                if (activeHandIndex < handMessages.size()) handMessages.set(activeHandIndex, msg); else handMessages.add(msg);
                showOverlay("BUST", new Color(0,0,0), Color.RED, 1600);
                statusLabel.setText("Hand " + (activeHandIndex+1) + " busted!");
                if (!advanceActiveHand()) { showDealerHoleCard = true; updateLabels(); dealerPlayAndSettle(); }
                return;
            }
            doubleButton.setEnabled(active.size() == 2 && bets.get(activeHandIndex) <= bankroll);
        });
    }

    private void onStand() {
        if (!inRound) return;
        resolved.set(activeHandIndex, true);
        // advance to next hand or finish
        if (!advanceActiveHand()) {
            showDealerHoleCard = true; updateLabels(); dealerPlayAndSettle();
        } else {
            statusLabel.setText("Now playing hand " + (activeHandIndex+1));
        }
    }

    private void onDouble() {
        if (!inRound) return;
        Hand active = playerHands.get(activeHandIndex);
        double currBet = bets.get(activeHandIndex);
        if (active.size() != 2 || currBet > bankroll) { statusLabel.setText("Cannot double."); return; }
        bankroll -= currBet;
        bets.set(activeHandIndex, currBet * 2);
        Card c = deck.deal();
        active.addCard(c);
        resolved.set(activeHandIndex, true);
        updateLabels();
        // animate the card then process results
        CardStackPanel psp = playerHandPanels.get(activeHandIndex);
        Component target = psp.getComponent(psp.getComponentCount() - 1);
        target.setVisible(false);
        Point deckOrigin = SwingUtilities.convertPoint(dealerCardsPanel, new Point(0, 0), getLayeredPane());
        animateDealToComponent(getLayeredPane(), deckOrigin, target, c, true, 360, () -> {
            if (active.getValue() == 21) {
                double b = bets.get(activeHandIndex);
                bankroll += b * 2; // return stake + winnings (1:1)
                showOverlay("WIN", new Color(8, 120, 40), Color.WHITE, 1600);
                statusLabel.setText("Hand " + (activeHandIndex+1) + " doubled to 21! You win $" + String.format("%.2f", (b)) + ".");
                updateLabels();
                if (!advanceActiveHand()) endRound();
                return;
            }
            if (!advanceActiveHand()) { showDealerHoleCard = true; updateLabels(); dealerPlayAndSettle(); }
        });
    }

    /** Handle the Fold button: if in round, give up immediately (forfeit current bets) and end the round.
     *  If not in a round, behave like resetRound().
     */
    private void onFold() {
        if (!inRound) { resetRound(); return; }
        // confirm fold action
        int res = JOptionPane.showConfirmDialog(this, "Are you sure you want to fold?", "Confirm Fold", JOptionPane.YES_NO_OPTION);
        if (res != JOptionPane.YES_OPTION) return;
        // Player gives up: mark all hands as resolved and set per-hand messages indicating loss
        double totalLost = 0.0;
        for (int i = 0; i < playerHands.size(); i++) {
            if (i < resolved.size()) resolved.set(i, true);
            double b = (i < bets.size() ? bets.get(i) : 0.0);
            totalLost += b;
            String msg = String.format("Folded. Lost $%.2f", b);
            if (i < handMessages.size()) handMessages.set(i, msg); else handMessages.add(msg);
        }
        // Reveal dealer hole card and update UI
        showDealerHoleCard = true;
        updateLabels();
    // show a FOLD overlay and set status (use same duration as other special overlays)
    showOverlay("FOLD", new Color(0,0,0), Color.RED, 1600);
        statusLabel.setText(String.format("You folded. Lost $%.2f", totalLost));

        // Animate each player hand flipping face-down, one card at a time using CardView.animateFlip
        if (!playerHandPanels.isEmpty()) {
            int maxDelay = 0;
            int perHandStagger = 120;
            int perCardStagger = 80;
            int flipDuration = 360;
            for (int hi = 0; hi < playerHandPanels.size(); hi++) {
                CardStackPanel psp = playerHandPanels.get(hi);
                int cardCount = psp.getComponentCount();
                for (int ci = 0; ci < cardCount; ci++) {
                    Component comp = psp.getComponent(ci);
                    if (comp instanceof CardView) {
                        CardView cv = (CardView) comp;
                        int delay = hi * perHandStagger + ci * perCardStagger;
                        cv.animateFlip(delay, flipDuration);
                        maxDelay = Math.max(maxDelay, delay);
                    }
                }
            }
            // schedule endRound after the last flip should be finished (on the EDT)
            int totalWait = maxDelay + flipDuration + 120;
            new javax.swing.Timer(totalWait, ev -> { ((javax.swing.Timer)ev.getSource()).stop(); SwingUtilities.invokeLater(() -> endRound()); }).start();
        } else {
            // no panels: just end round
            endRound();
        }
    }

    private void onSplit() {
        if (!inRound) return;
        if (playerHands.size() >= 4) { statusLabel.setText("Max splits reached."); return; }
        Hand h = playerHands.get(activeHandIndex);
        if (!h.canSplit()) { statusLabel.setText("Cannot split this hand."); return; }
        double curr = bets.get(activeHandIndex);
        if (curr > bankroll) { statusLabel.setText("Not enough bankroll to split."); return; }
        // perform split
        bankroll -= curr;
        // move the second card into a new hand explicitly to ensure original hand loses the card
        Hand newHand = new Hand();
        if (h.getCards().size() >= 2) {
            Card second = h.getCards().remove(1);
            newHand.addCard(second);
        }
        // mark both hands as coming from a split
        h.fromSplit = true;
        newHand.fromSplit = true;
        // deal one card to each hand to complete the split
        h.addCard(deck.deal());
        newHand.addCard(deck.deal());
        // insert new hand state next to the original
        playerHands.add(activeHandIndex+1, newHand);
        bets.add(activeHandIndex+1, curr);
        resolved.add(activeHandIndex+1, false);
        // ensure handMessages keeps in sync
        if (handMessages.size() <= activeHandIndex) {
            while (handMessages.size() <= activeHandIndex) handMessages.add("");
        }
        handMessages.add(activeHandIndex+1, "");
        // update panels (create card views for the newly dealt cards but hide them briefly)
        updateLabels();
        // animate the two new cards into place: original hand's new card and the new hand's card
        CardStackPanel orig = playerHandPanels.get(activeHandIndex);
        CardStackPanel added = playerHandPanels.get(activeHandIndex + 1);
        Component t1 = orig.getComponent(orig.getComponentCount() - 1);
        Component t2 = added.getComponent(added.getComponentCount() - 1);
        t1.setVisible(false); t2.setVisible(false);
        Point deckOrigin = SwingUtilities.convertPoint(dealerCardsPanel, new Point(0, 0), getLayeredPane());
        final java.util.concurrent.atomic.AtomicInteger remaining = new java.util.concurrent.atomic.AtomicInteger(2);
        animateDealToComponent(getLayeredPane(), deckOrigin, t1, orig instanceof CardStackPanel ? null : null, true, 360, () -> {
            if (remaining.decrementAndGet() == 0) {
                statusLabel.setText("Hand split. Now playing hand " + (activeHandIndex+1));
                updateLabels();
            }
        });
        // slight stagger for second card
        new javax.swing.Timer(100, ev -> { ((javax.swing.Timer)ev.getSource()).stop();
            animateDealToComponent(getLayeredPane(), deckOrigin, t2, null, true, 360, () -> {
                if (remaining.decrementAndGet() == 0) {
                    statusLabel.setText("Hand split. Now playing hand " + (activeHandIndex+1));
                    updateLabels();
                }
            });
        }).start();
    }

    private void dealerPlayAndSettle() {
        // dealer plays with animated draws. We'll perform draws sequentially and animate each.
    final Point deckOrigin = SwingUtilities.convertPoint(dealerCardsPanel, new Point(0, 0), getLayeredPane());
    final Runnable[] stepRef = new Runnable[1];
    stepRef[0] = () -> {
                if (dealerShouldHit(dealer)) {
                    Card c = deck.deal();
                    dealer.addCard(c);
                    updateLabels();
                    // animate the recently added dealer card (last component)
                    if (dealerCardsPanel.getComponentCount() > 0) {
                        Component target = dealerCardsPanel.getComponent(dealerCardsPanel.getComponentCount() - 1);
                        target.setVisible(false);
                        animateDealToComponent(getLayeredPane(), deckOrigin, target, c, true, 360, () -> SwingUtilities.invokeLater(stepRef[0]));
                        return;
                    }
                    // if no component found, just continue
                    SwingUtilities.invokeLater(stepRef[0]);
                } else {
                    updateLabels();
                    settleBets();
                    endRound();
                }
            };
    // kick off
    SwingUtilities.invokeLater(stepRef[0]);
    }

    // Overlay helper: show a full-screen overlay with text, background/foreground colors and fade for ms milliseconds
    private void showOverlay(String text, Color bg, Color fg, int ms) {
        // Decide if this is a special (BUST/BLACKJACK) overlay
        boolean isBust = text != null && text.equalsIgnoreCase("BUST");
        boolean isBlackjack = text != null && text.toUpperCase().contains("BLACKJACK");

        // If bust/blackjack, extend duration slightly so they're more noticeable
        final int extraMsForSpecial = 600; // bump duration for prominence
        if (isBust || isBlackjack) ms = ms + extraMsForSpecial;

        // put overlay over content area
        Rectangle r = getLayeredPane().getBounds();
        overlay.setBounds(0, 0, r.width, r.height);
        // configure overlay state
        overlay.setOverlayText(text);
        // For blackjack and bust use same backdrop styling; overlay paints color per text
        overlay.setOverlayColors(bg, fg);
        overlayAlpha = 1.0f;
        overlay.setVisible(true);
        overlay.repaint();
    // Play sounds for specific overlays
    boolean isWinOverlay = text != null && text.equalsIgnoreCase("WIN");
    boolean isBankruptOverlay = text != null && text.equalsIgnoreCase("BANKRUPT");
    boolean isLoseOverlay = text != null && (text.equalsIgnoreCase("LOSE") || text.equalsIgnoreCase("FOLD") || text.equalsIgnoreCase("BUST"));
    boolean isPushOverlay = text != null && text.equalsIgnoreCase("PUSH");
    boolean isBlackjackOverlay = text != null && text.toUpperCase().contains("BLACKJACK");
    if (isBankruptOverlay) playSoundDebounced("BANKRUPT", () -> playSadTrombone());
    else if (isBlackjackOverlay) playSoundDebounced("BLACKJACK", () -> playBlackjackSynth());
    else if (isWinOverlay) playSoundDebounced("WIN", () -> playCashRegister());
    else if (isLoseOverlay) playSoundDebounced("LOSE", () -> playLoseSynth());
    else if (isPushOverlay) playSoundDebounced("PUSH", () -> playPushSynth());

        // appear immediately, then fade slowly. hold for 300ms, then fade
        final int holdMs = 300;
        final int interval = 40; // update interval ~25fps
        final int fadeMs = Math.max(100, ms - holdMs);
        final long start = System.currentTimeMillis();

        Timer t = new Timer(interval, null);
        t.addActionListener(ev -> {
            // if overlay is locked (modal selection like bankrupt), keep it visible and skip fading
            if (overlayLocked) {
                overlayAlpha = 1.0f;
                overlay.repaint();
                return;
            }
            long elapsed = System.currentTimeMillis() - start;
            if (elapsed <= holdMs) {
                overlayAlpha = 1.0f;
                overlay.repaint();
                return;
            }
            float p = (float)(elapsed - holdMs) / (float)fadeMs;
            overlayAlpha = Math.max(0f, 1.0f - p);
            overlay.repaint();
            if (overlayAlpha <= 0f) { overlay.setVisible(false); t.stop(); }
        });
        t.setInitialDelay(0);
        t.start();
    }

    // compute best blackjack value for a list of cards (handles aces)
    private static int computeValue(List<Card> cards) {
        int total = 0, aces = 0;
        for (Card c : cards) {
            if ("A".equals(c.rank)) { total += 11; aces++; }
            else if ("JQK".contains(c.rank)) total += 10;
            else total += Integer.parseInt(c.rank);
        }
        while (total > 21 && aces > 0) { total -= 10; aces--; }
        return total;
    }

    /** Advance to the next unresolved player hand. Returns true if an active hand was set. */
    private boolean advanceActiveHand() {
        for (int i = activeHandIndex + 1; i < playerHands.size(); i++) {
            if (!resolved.get(i)) { activeHandIndex = i; updateLabels(); return true; }
        }
        for (int i = 0; i <= activeHandIndex; i++) {
            if (!resolved.get(i)) { activeHandIndex = i; updateLabels(); return true; }
        }
        return false;
    }

    private void settleBets() {
        StringBuilder sb = new StringBuilder();
        int dv = dealer.getValue();
        boolean dealerBJ = dealer.isBlackjack();
        // track whether player had a natural blackjack this round (for Superluck activation)
        boolean hadPlayerBlackjackThisRound = false;
        if (dealerBJ && insuranceAmount > 0) {
            double insPayout = insuranceAmount * 3.0;
            bankroll += insPayout;
            sb.append(String.format("Insurance pays: $%.2f. ", insPayout));
        }
            StringBuilder overall = new StringBuilder();
            for (int i = 0; i < playerHands.size(); i++) {
                Hand h = playerHands.get(i);
                double b = bets.get(i);
                String msg = "";
                if (dealerBJ) {
                    if (h.isBlackjack()) {
                        bankroll += b;
                        msg = "Push (House blackjack). Bet returned: $" + String.format("%.2f", b);
                        showOverlay("PUSH", new Color(80,80,80), Color.WHITE, 1600);
                    } else {
                        msg = "House has Blackjack. You lose $" + String.format("%.2f", b);
                        showOverlay("LOSE", new Color(0,0,0), Color.RED, 1600);
                    }
                    handMessages.set(i, msg);
                    overall.append(msg).append("  ");
                    continue;
                }
                if (h.isBlackjack()) {
                    hadPlayerBlackjackThisRound = true;
                    double payout = b * 2.5; bankroll += payout;
                    msg = "Blackjack! You win $" + String.format("%.2f", (payout - b));
                    showOverlay("BLACKJACK!", new Color(8, 120, 40), Color.WHITE, 1600);
                    handMessages.set(i, msg);
                    overall.append(msg).append("  ");
                    continue;
                }
                int pv = h.getValue();
                if (pv > 21) {
                    msg = "Busted. Lost $" + String.format("%.2f", b);
                    // If we already recorded a busted message earlier (e.g., during onHit), skip re-showing the overlay
                    String existing = (i < handMessages.size()) ? handMessages.get(i) : null;
                    if (existing == null || !existing.toLowerCase().contains("busted")) {
                        showOverlay("BUST", new Color(0,0,0), Color.RED, 1600);
                    }
                    // record/overwrite per-hand message
                    if (i < handMessages.size()) handMessages.set(i, msg); else handMessages.add(msg);
                    overall.append(msg).append("  ");
                    continue;
                }
                if (dv > 21) {
                    bankroll += b * 2;
                    msg = "House busted. You win $" + String.format("%.2f", b);
                    showOverlay("WIN", new Color(8, 120, 40), Color.WHITE, 1600);
                    handMessages.set(i, msg);
                    overall.append(msg).append("  ");
                    continue;
                }
                if (pv > dv) {
                    bankroll += b * 2;
                    msg = String.format("You win $%.2f! %d vs %d.", b, pv, dv);
                    showOverlay("WIN", new Color(8, 120, 40), Color.WHITE, 1600);
                } else if (pv < dv) {
                    msg = String.format("House wins. You lose $%.2f.", b);
                    showOverlay("LOSE", new Color(0,0,0), Color.RED, 1600);
                } else {
                    bankroll += b;
                    msg = String.format("Push (tie): %d. Bet returned: $%.2f.", pv, b);
                    showOverlay("PUSH", new Color(80, 80, 80), Color.WHITE, 1600);
                }
                handMessages.set(i, msg);
                overall.append(msg).append("  ");
            }
            // show a concise overall summary at the top and per-hand details above hands
            statusLabel.setText(overall.toString());

            // If bankroll has been exhausted, declare bankrupt and show overlay
            if (bankroll <= 0.0) {
                // show a BANKRUPT overlay and offer restart or exit
                showOverlay("BANKRUPT", new Color(30, 10, 10), Color.WHITE, 2000);
                // End the round and present options to the player
                inRound = false;
                hitButton.setEnabled(false); standButton.setEnabled(false); doubleButton.setEnabled(false);
                betButton.setEnabled(false); betField.setEnabled(false);
                // Use invokeLater to ensure dialog appears on the EDT
                SwingUtilities.invokeLater(() -> handleBankrupt());
            }

            // Update consecutive loss counter for bad-luck protection:
            // if the player lost every hand this round, increment the counter; otherwise reset.
            int lostHands = 0;
            int totalHands = playerHands.size();
            for (int i = 0; i < playerHands.size(); i++) {
                String m = handMessages.get(i).toLowerCase();
                if (m.contains("lose") || m.contains("lost") || m.contains("busted") || m.contains("house has blackjack")) {
                    lostHands++;
                }
            }
            if (totalHands > 0 && lostHands == totalHands) {
                consecutiveLosses++;
            } else {
                // any win or push resets the streak
                consecutiveLosses = 0;
            }
            // persist streak so it survives restarts
            // also update Superluck history and activation
            recentRoundBlackjacks.add(hadPlayerBlackjackThisRound);
            if (recentRoundBlackjacks.size() > 5) recentRoundBlackjacks.removeFirst();
            // If player had two blackjacks within the last 5 rounds, activate Superluck
            int bjCount = 0; for (Boolean b : recentRoundBlackjacks) if (b != null && b) bjCount++;
            if (!superluckActive && bjCount >= 2) {
                // Activate Superluck silently (no overlay or status message)
                superluckActive = true;
            }
            // If Superluck is active and the player has lost 3 rounds in a row, deactivate Superluck
            if (superluckActive && consecutiveLosses >= 3) {
                // Deactivate Superluck silently
                superluckActive = false;
            }
            saveConfig();
    }

    private void endRound() {
        inRound = false;
        currentBet = 0;
        hitButton.setEnabled(false);
        standButton.setEnabled(false);
        doubleButton.setEnabled(false);
        // Only allow placing new bets if the player still has funds
        if (bankroll > 0.0) betButton.setEnabled(true); else betButton.setEnabled(false);
        betField.setEnabled(true);
        bankrollLabel.setText(String.format("Credit: $%.2f", bankroll));
        saveBankroll(bankroll);
    }

    private void resetRound() {
        // Reset any current round and allow new bet
        inRound = false;
        currentBet = 0;
        hitButton.setEnabled(false);
        standButton.setEnabled(false);
        doubleButton.setEnabled(false);
        betButton.setEnabled(true);
        betField.setEnabled(true);
    // clear card panels
    // playerLabel and dealerLabel were replaced by panels
        statusLabel.setText("Ready for next round.");
        showDealerHoleCard = false;
        dealerCardsPanel.clear();
    playerHandsContainer.removeAll();
    playerHandPanels.clear();
        playerHands.clear(); bets.clear(); resolved.clear();
    handMessages.clear();
        dealerCardsPanel.revalidate(); dealerCardsPanel.repaint();
        playerHandsContainer.revalidate(); playerHandsContainer.repaint();
    }

    /** Called when the player runs out of bankroll. Presents a Restart or Exit choice. */
    private void handleBankrupt() {
        // Show an in-overlay modal with Restart / Exit buttons
        SwingUtilities.invokeLater(() -> showBankruptOverlay());
    }

    private void restartGame() {
        // Reset bankroll to a default starting amount and persist
        bankroll = 100.0;
        saveBankroll(bankroll);
        // Reset UI/game state
        resetRound();
        dealer = new Hand(); player = new Hand();
        dealerCardsPanel.clear(); playerHandsContainer.removeAll(); playerHandPanels.clear();
        playerHands.clear(); bets.clear(); resolved.clear(); handMessages.clear();
        showDealerHoleCard = false;
        statusLabel.setText("Game restarted. Good luck!");
        // Allow betting again
        betButton.setEnabled(true); betField.setEnabled(true);
        bankrollLabel.setText(String.format("Credit: $%.2f", bankroll));
        updateLabels();
    }

    // Panel used when bankrupt to present Restart/Exit inside the overlay
    private JPanel bankruptChoicePanel = null;

    // Show a modal-looking panel inside the overlay offering Restart and Exit.
    private void showBankruptOverlay() {
        // Ensure overlay is visible and shows the BANKRUPT message
    overlay.setOverlayText("BANKRUPT");
        overlay.setOverlayColors(new Color(30, 10, 10), Color.WHITE);
        overlayAlpha = 1.0f;
    // lock overlay so it doesn't auto-fade until user chooses
    overlayLocked = true;
    // ensure overlay covers the entire layered pane so it can paint and receive input
    Rectangle full = getLayeredPane().getBounds();
    overlay.setBounds(0, 0, full.width, full.height);
    // disable controls so user cannot start new rounds while bankrupt prompt is shown
    hitButton.setEnabled(false); standButton.setEnabled(false); doubleButton.setEnabled(false); splitButton.setEnabled(false);
    betButton.setEnabled(false); betField.setEnabled(false);
    overlay.setVisible(true);
        overlay.repaint();
    // Note: overlay sound is played by showOverlay("BANKRUPT") so do not play it again here.

            // Remove any existing bankrupt panel
            if (bankruptChoicePanel != null) {
                overlay.remove(bankruptChoicePanel);
                bankruptChoicePanel = null;
            }

            // Create centered choice panel (but don't add it yet — we'll show it after a short delay)
            JPanel inner = new JPanel(new BorderLayout()) {
                @Override
                protected void paintComponent(Graphics g) {
                    Graphics2D g2 = (Graphics2D) g.create();
                    try {
                        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                        int arc = 18;
                        g2.setColor(new Color(40, 20, 20, 230));
                        g2.fillRoundRect(0, 0, getWidth(), getHeight(), arc, arc);
                        // clip children to rounded rect for clean corners
                        Shape old = g2.getClip();
                        g2.setClip(new java.awt.geom.RoundRectangle2D.Float(0, 0, getWidth(), getHeight(), arc, arc));
                        super.paintChildren(g2);
                        g2.setClip(old);
                    } finally { g2.dispose(); }
                }
            };
            inner.setOpaque(false);
            inner.setBorder(BorderFactory.createEmptyBorder(12, 16, 12, 16));

            JLabel msg = new JLabel("You are bankrupt. Restart with $100 or Exit?");
            msg.setForeground(Color.WHITE);
            msg.setHorizontalAlignment(SwingConstants.CENTER);
            inner.add(msg, BorderLayout.CENTER);

            JPanel btns = new JPanel(new FlowLayout(FlowLayout.CENTER, 12, 8));
            btns.setOpaque(false);
            JButton restartBtn = new JButton("Restart");
            JButton exitBtn = new JButton("Exit");
            btns.add(restartBtn); btns.add(exitBtn);
            inner.add(btns, BorderLayout.SOUTH);

            // Wrap so we can set bounds and center
            bankruptChoicePanel = new JPanel(null);
            bankruptChoicePanel.setOpaque(false);
            bankruptChoicePanel.add(inner);

            // compute size and center in layered pane
            Rectangle r = getLayeredPane().getBounds();
            int w = Math.min(520, Math.max(360, r.width / 3));
            int h = 120;
            int x = (r.width - w) / 2;
            int y = (r.height - h) / 2;
            bankruptChoicePanel.setBounds(x, y, w, h);
            inner.setBounds(0, 0, w, h);

        // Delay adding the choice panel and enabling modal input by 1500ms so the BANKRUPT text appears first
        Timer delayed = new Timer(1500, null);
            delayed.addActionListener(ev -> {
                ((Timer)ev.getSource()).stop();
                // Add to overlay so it's visually on top of the faded background
                overlay.setLayout(null);
                overlay.add(bankruptChoicePanel);
                // block input to underlying components while modal is active
                enableOverlayInputBlock(true);
                overlay.revalidate(); overlay.repaint();
            });
            delayed.setRepeats(false);
        delayed.setInitialDelay(1500);
            delayed.start();

            // wire actions (they will work once buttons are added to the overlay)
            restartBtn.addActionListener(ev -> {
                // unlock overlay and remove modal
                overlayLocked = false;
                enableOverlayInputBlock(false);
                if (bankruptChoicePanel != null) overlay.remove(bankruptChoicePanel);
                bankruptChoicePanel = null;
                overlay.setVisible(false);
                restartGame();
            });
            exitBtn.addActionListener(ev -> {
                overlayLocked = false;
                enableOverlayInputBlock(false);
                System.exit(0);
            });
    }

    // Enable or disable input-blocking listeners on the overlay so underlying components cannot be interacted with.
    private void enableOverlayInputBlock(boolean enable) {
        if (enable) {
            // create listeners if needed
            if (overlayMouseBlock == null) {
                overlayMouseBlock = new MouseAdapter() {
                    @Override public void mousePressed(MouseEvent e) { e.consume(); }
                    @Override public void mouseReleased(MouseEvent e) { e.consume(); }
                    @Override public void mouseClicked(MouseEvent e) { e.consume(); }
                };
            }
            if (overlayMotionBlock == null) {
                overlayMotionBlock = new MouseMotionListener() {
                    public void mouseDragged(MouseEvent e) { e.consume(); }
                    public void mouseMoved(MouseEvent e) { e.consume(); }
                };
            }
            if (overlayWheelBlock == null) {
                overlayWheelBlock = new MouseWheelListener() { public void mouseWheelMoved(MouseWheelEvent e) { e.consume(); } };
            }
            if (overlayKeyBlock == null) {
                overlayKeyBlock = new KeyAdapter() { @Override public void keyPressed(KeyEvent e) { e.consume(); } };
            }
            overlay.addMouseListener(overlayMouseBlock);
            overlay.addMouseMotionListener(overlayMotionBlock);
            overlay.addMouseWheelListener(overlayWheelBlock);
            overlay.addKeyListener(overlayKeyBlock);
            overlay.setFocusable(true);
            overlay.requestFocusInWindow();
        } else {
            if (overlayMouseBlock != null) overlay.removeMouseListener(overlayMouseBlock);
            if (overlayMotionBlock != null) overlay.removeMouseMotionListener(overlayMotionBlock);
            if (overlayWheelBlock != null) overlay.removeMouseWheelListener(overlayWheelBlock);
            if (overlayKeyBlock != null) overlay.removeKeyListener(overlayKeyBlock);
            overlay.setFocusable(false);
            // transfer focus back to main window
            this.requestFocusInWindow();
        }
    }

    private void updateLabels() {
        // rebuild card panels
        dealerCardsPanel.clear();
        if (dealer != null) {
                for (int i = 0; i < dealer.getCards().size(); i++) {
                Card c = dealer.getCards().get(i);
                boolean face = showDealerHoleCard || i == 0; // show first card, hide hole when appropriate
                dealerCardsPanel.addCardView(new CardView(c, face));
            }
        }

        playerHandsContainer.removeAll();
        playerHandPanels.clear();
        for (int hi = 0; hi < playerHands.size(); hi++) {
            Hand h = playerHands.get(hi);
            CardStackPanel psp = new CardStackPanel();
            for (Card c : h.getCards()) psp.addCardView(new CardView(c, true));
            // Do not draw a colored outline around individual hands; let the felt backdrop be continuous.
            psp.setBorder(null);
            playerHandPanels.add(psp);
            playerHandsContainer.add(psp);
            
            // create info label above the cards (player requested: labels above player cards)
            double bet = 0.0;
            if (hi < bets.size() && bets.get(hi) != null) bet = bets.get(hi);
            String infoText = String.format("Bet: $%.2f   Value: %d", bet, h.getValue());
            JLabel info = new JLabel(infoText);
            info.setHorizontalAlignment(SwingConstants.CENTER);
            // make info text bold for legibility
            info.setFont(info.getFont().deriveFont(Font.BOLD));
            JPanel handBox = new JPanel(new BorderLayout());
            // make the per-hand container transparent so the felt shows through (match House area)
            handBox.setOpaque(false);
            // Info box: a small panel that paints a translucent rounded rectangle behind the text
            JPanel infoBox = new JPanel(new BorderLayout()) {
                @Override
                protected void paintComponent(Graphics g) {
                    Graphics2D g2 = (Graphics2D) g.create();
                    try {
                        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                        Color bg = getBackground();
                        g2.setColor(bg);
                        int arc = 16; // slightly rounder
                        // draw rounded rect
                        g2.fillRoundRect(0, 0, getWidth(), getHeight(), arc, arc);
                        // clip children to rounded rect so corners don't show sharp edges
                        java.awt.geom.RoundRectangle2D rr = new java.awt.geom.RoundRectangle2D.Float(0,0,getWidth(),getHeight(), arc, arc);
                        g2.setClip(rr);
                    } finally { /* keep g2 for super.paintComponent to use clip */ }
                    super.paintComponent(g);
                }
            };
            infoBox.setOpaque(false);
            infoBox.setBorder(BorderFactory.createEmptyBorder(4,8,4,8));
            // make the per-hand info (Bet/Value) visible: black on night's light pill, white on light's dark pill
            info.setForeground(NIGHT_MODE ? Color.BLACK : Color.WHITE);
            info.setOpaque(false);
            // set background color on the info box (translucent)
            infoBox.setBackground(NIGHT_MODE ? new Color(255,255,255,160) : new Color(0,0,0,120));
            infoBox.add(info, BorderLayout.CENTER);
            // show a small badge when this hand originates from a split
            if (h.fromSplit) {
                JLabel badge = new JLabel("SPLIT");
                badge.setFont(badge.getFont().deriveFont(Font.BOLD, 10f));
                badge.setForeground(NIGHT_MODE ? new Color(255, 209, 77) : new Color(180, 30, 30));
                badge.setOpaque(false);
                infoBox.add(badge, BorderLayout.EAST);
            }
            // Only add the info pill if there is text to show; otherwise omit it so no empty pill is drawn
            if (infoText != null && !infoText.trim().isEmpty()) {
                handBox.add(infoBox, BorderLayout.NORTH);
            }
            handBox.add(psp, BorderLayout.CENTER);
            playerHandsContainer.add(handBox);
        }

        // update dealer value label (show hole logic)
        if (dealer != null) {
            if (showDealerHoleCard) {
                dealerValueLabel.setText("Value: " + dealer.getValue());
            } else {
                // show numeric total of visible dealer cards (only first card is visible during play)
                if (!dealer.getCards().isEmpty()) {
                    List<Card> visible = new ArrayList<>(); visible.add(dealer.getCards().get(0));
                    int v = computeValue(visible);
                    dealerValueLabel.setText("Shown value: " + v);
                } else dealerValueLabel.setText("");
            }
    } else dealerValueLabel.setText("");
    // show/hide dealer info pill depending on whether there's text to display
    if (dealerInfoBox != null) dealerInfoBox.setVisible(dealerValueLabel.getText() != null && !dealerValueLabel.getText().trim().isEmpty());
        dealerCardsPanel.revalidate(); dealerCardsPanel.repaint();
        playerHandsContainer.revalidate(); playerHandsContainer.repaint();
        bankrollLabel.setText("Credit: $" + String.format("%.2f", bankroll));
    // Update split and double button enabled state for the active hand
    try {
        boolean canSplit = inRound && activeHandIndex >= 0 && activeHandIndex < playerHands.size()
            && playerHands.get(activeHandIndex).canSplit()
            && bets.size() > activeHandIndex && bets.get(activeHandIndex) <= bankroll;
        splitButton.setEnabled(canSplit);
        boolean canDouble = inRound && activeHandIndex >= 0 && activeHandIndex < playerHands.size()
            && playerHands.get(activeHandIndex).size() == 2
            && bets.size() > activeHandIndex && bets.get(activeHandIndex) <= bankroll;
        doubleButton.setEnabled(canDouble);
    } catch (Exception ex) { /* defensive: if something unexpected, disable split/double */ splitButton.setEnabled(false); doubleButton.setEnabled(false); }
    }

    private double loadBankroll() {
        File file = new File("bankroll.txt");
        if (file.exists()) {
            try {
                BufferedReader reader = new BufferedReader(new FileReader(file));
                String line = reader.readLine();
                reader.close();
                if (line != null && !line.trim().isEmpty()) {
                    return Double.parseDouble(line.trim());
                }
            } catch (IOException | NumberFormatException e) {
                // fallthrough
            }
        }
        return 100.0;
    }

    private void saveBankroll(double b) {
        File file = new File("bankroll.txt");
        try {
            FileWriter writer = new FileWriter(file);
            writer.write(String.format("%.2f", b));
            writer.close();
        } catch (IOException e) {
            // ignore
        }
    }

    private void loadConfig() {
        File file = new File("blackjack.conf");
        dealerHitsSoft17 = false;
        // default night mode = false (light)
        NIGHT_MODE = false;
        consecutiveLosses = 0;
        if (file.exists()) {
            try {
                BufferedReader reader = new BufferedReader(new FileReader(file));
                String line;
                while ((line = reader.readLine()) != null) {
                    String s = line.trim();
                    if (s.startsWith("dealerHitsSoft17")) {
                        String[] parts = s.split("=", 2);
                        if (parts.length == 2) {
                            dealerHitsSoft17 = Boolean.parseBoolean(parts[1].trim());
                        }
                    } else if (s.startsWith("nightMode")) {
                        String[] parts = s.split("=", 2);
                        if (parts.length == 2) {
                            NIGHT_MODE = Boolean.parseBoolean(parts[1].trim());
                        }
                    } else if (s.startsWith("consecutiveLosses")) {
                        String[] parts = s.split("=", 2);
                        if (parts.length == 2) {
                            try { consecutiveLosses = Integer.parseInt(parts[1].trim()); } catch (NumberFormatException ex) { consecutiveLosses = 0; }
                        }
                    } else if (s.startsWith("superluckActive")) {
                        String[] parts = s.split("=", 2);
                        if (parts.length == 2) {
                            superluckActive = Boolean.parseBoolean(parts[1].trim());
                        }
                    } else if (s.startsWith("audioMuted")) {
                        String[] parts = s.split("=", 2);
                        if (parts.length == 2) {
                            audioMuted = Boolean.parseBoolean(parts[1].trim());
                        }
                    } else if (s.startsWith("recentBJs")) {
                        String[] parts = s.split("=", 2);
                        if (parts.length == 2) {
                            recentRoundBlackjacks.clear();
                            String[] vals = parts[1].trim().split(",");
                            for (String v : vals) {
                                v = v.trim();
                                if (v.isEmpty()) continue;
                                recentRoundBlackjacks.add("1".equals(v) || "true".equalsIgnoreCase(v));
                            }
                        }
                    } else if (s.startsWith("windowBounds")) {
                        String[] parts = s.split("=", 2);
                        if (parts.length == 2) {
                            String[] nums = parts[1].trim().split(",");
                            try {
                                if (nums.length >= 4) {
                                    savedWindowX = Integer.parseInt(nums[0].trim());
                                    savedWindowY = Integer.parseInt(nums[1].trim());
                                    savedWindowW = Integer.parseInt(nums[2].trim());
                                    savedWindowH = Integer.parseInt(nums[3].trim());
                                }
                            } catch (NumberFormatException ex) { /* ignore */ }
                        }
                    }
                }
                reader.close();
            } catch (IOException e) { /* ignore */ }
        }
    }

    private void saveConfig() {
        File file = new File("blackjack.conf");
        String content = "nightMode=" + NIGHT_MODE + System.lineSeparator();
        content += "dealerHitsSoft17=" + dealerHitsSoft17 + System.lineSeparator();
        content += "consecutiveLosses=" + consecutiveLosses + System.lineSeparator();
        content += "superluckActive=" + superluckActive + System.lineSeparator();
        content += "audioMuted=" + audioMuted + System.lineSeparator();
        // persist recent BJ history as comma-separated 0/1
        StringBuilder rb = new StringBuilder();
        for (int i = 0; i < recentRoundBlackjacks.size(); i++) {
            if (i > 0) rb.append(',');
            rb.append(recentRoundBlackjacks.get(i) ? '1' : '0');
        }
        content += "recentBJs=" + rb.toString() + System.lineSeparator();
        // window bounds
        content += "windowBounds=" + savedWindowX + "," + savedWindowY + "," + savedWindowW + "," + savedWindowH + System.lineSeparator();
        try {
            FileWriter writer = new FileWriter(file);
            writer.write(content);
            writer.close();
        } catch (IOException e) { /* ignore */ }
    }

    /** Dealer hitting rules. Return true if dealer should hit. */
    private boolean dealerShouldHit(Hand dealerHand) {
        int val = dealerHand.getValue();
        if (val < 17) return true;
        if (val == 17) {
            if (dealerHand.isSoft17()) {
                return dealerHitsSoft17; // hit on soft17 only if configured
            }
            return false; // hard 17 -> stand
        }
        return false; // 18+ stand
    }

    // --- Inner classes for Card, Deck, Hand (simple textual representation) ---
    static class Card {
        final String rank;
        final String suit;

        Card(String rank, String suit) { this.rank = rank; this.suit = suit; }

        int value() {
            if ("JQK".contains(rank)) return 10;
            if ("A".equals(rank)) return 11;
            return Integer.parseInt(rank);
        }

        @Override
        public String toString() { return rank + suit; }
    }

    static class Deck {
        private final List<Card> cards = new ArrayList<>();
        Deck() {
            String[] suits = {"♠","♥","♦","♣"};
            String[] ranks = {"2","3","4","5","6","7","8","9","10","J","Q","K","A"};
            for (String s: suits) for (String r: ranks) cards.add(new Card(r,s));
        }
        void shuffle() { Collections.shuffle(cards); }
        Card deal() { if (cards.isEmpty()) throw new IllegalStateException("Deck empty"); return cards.remove(cards.size()-1); }

        // Remove and return the first card found in the remaining deck with the given rank (search from top/end).
        Card removeCardByRank(String rank) {
            for (int i = cards.size()-1; i >= 0; i--) {
                if (cards.get(i).rank.equals(rank)) return cards.remove(i);
            }
            return null;
        }

        // Remove and return the first 10-valued card found (10, J, Q, K) from the remaining deck.
        Card removeAnyTenValue() {
            for (int i = cards.size()-1; i >= 0; i--) {
                String r = cards.get(i).rank;
                if ("10JQK".contains(r)) return cards.remove(i);
            }
            return null;
        }
    }

    static class Hand {
        private final List<Card> cards = new ArrayList<>();
        // whether this hand was created as a result of a split
        boolean fromSplit = false;
        void addCard(Card c) { cards.add(c); }
        int size() { return cards.size(); }
        boolean isBlackjack() { return cards.size() == 2 && getValue() == 21; }
        int getValue() {
            int total = 0, aces = 0;
            for (Card c: cards) { total += c.value(); if ("A".equals(c.rank)) aces++; }
            while (total > 21 && aces > 0) { total -= 10; aces--; }
            return total;
        }
        boolean isSoft17() {
            int raw = 0, aces = 0;
            for (Card c: cards) { if ("A".equals(c.rank)) { aces++; raw+=1; } else raw += c.value(); }
            return aces>0 && raw+10==17;
        }
        List<Card> getCards() { return cards; }
        boolean canSplit() {
            if (cards.size() != 2) return false;
            String r0 = cards.get(0).rank;
            String r1 = cards.get(1).rank;
            // allow exact rank match (e.g., 8+8, A+A)
            if (r0.equals(r1)) return true;
            // allow splitting two face cards (J, Q, K) even if ranks differ (e.g., J+K)
            String faces = "JQK";
            if (faces.contains(r0) && faces.contains(r1)) return true;
            return false;
        }
    // splitOffSecond() removed — splitting handled inline to keep behavior explicit
        @Override
        public String toString() {
            // Return ranks only (omit suit glyphs) so status messages are less noisy.
            StringBuilder sb = new StringBuilder();
            for (int i=0;i<cards.size();i++) {
                if (i>0) sb.append(", ");
                sb.append(cards.get(i).rank);
            }
            return sb.toString();
        }
    }

    /** Simple component that paints a playing card (no external images). */
    static class CardView extends JComponent {
        private final Card card;
        private boolean faceUp;
        private static final int W = 72, H = 96;
        // flip animation state: -1 = idle, otherwise 0..1
        private float flipProgress = -1f;
        private boolean flipSwapped = false;

        CardView(Card card, boolean faceUp) { this.card = card; this.faceUp = faceUp; setPreferredSize(new Dimension(W, H)); }

        /** Animate a smooth flip to the opposite face. delayMs is the initial delay before starting; durationMs is total flip duration. */
        void animateFlip(int delayMs, int durationMs) {
            if (flipProgress >= 0f) return; // already animating
            final boolean startFace = faceUp;
            flipProgress = 0f; flipSwapped = false;
            int interval = 30; // ~33fps
            final long start = System.currentTimeMillis() + Math.max(0, delayMs);
            Timer t = new Timer(interval, null);
            t.addActionListener(ev -> {
                long now = System.currentTimeMillis();
                if (now < start) return;
                float p = (now - start) / (float)Math.max(1, durationMs);
                if (p >= 1f) p = 1f;
                flipProgress = p;
                // swap face at midpoint
                if (!flipSwapped && p >= 0.5f) { faceUp = !startFace; flipSwapped = true; }
                repaint();
                if (p >= 1f) { flipProgress = -1f; t.stop(); }
            });
            t.setInitialDelay(0);
            t.start();
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                // draw drop shadow
                int shadowOffset = 6;
                g2.setColor(new Color(0,0,0,90));
                g2.fillRoundRect(2 + shadowOffset, 2 + shadowOffset, W-4, H-4, 12, 12);

                // handle flip transform if animating
                boolean anim = flipProgress >= 0f;
                double scaleX = 1.0;
                if (anim) {
                    double angle = flipProgress * Math.PI; // 0..PI
                    scaleX = Math.abs(Math.cos(angle));
                    // transform around center of card
                    int cx = getWidth()/2; int cy = getHeight()/2;
                    g2.translate(cx, cy);
                    g2.scale(scaleX, 1.0);
                    g2.translate(-cx, -cy);
                }

                // background (card face/back) - decide what to draw based on progress
                boolean showingFace = true;
                if (anim) {
                    showingFace = (flipProgress < 0.5f) ? !(!faceUp) : faceUp; // before midpoint show starting face; after midpoint show target face
                } else showingFace = faceUp;

                if (showingFace) {
                    Color faceBg = NIGHT_MODE ? new Color(40, 40, 45) : Color.WHITE;
                    Color faceBorder = NIGHT_MODE ? new Color(180, 180, 180) : Color.BLACK;
                    g2.setColor(faceBg);
                    g2.fillRoundRect(2, 2, W-4, H-4, 12, 12);
                    g2.setColor(faceBorder);
                    g2.drawRoundRect(2, 2, W-4, H-4, 12, 12);
                    // rank and suit top-left
                    String suit = card.suit;
                    String rank = card.rank;
                    boolean red = "♥♦".contains(suit);
                    g2.setColor(red ? Color.RED : (NIGHT_MODE ? Color.LIGHT_GRAY : Color.BLACK));
                    g2.setFont(g2.getFont().deriveFont(Font.BOLD, 16f));
                    FontMetrics fm = g2.getFontMetrics();
                    g2.drawString(rank, 8, 22);
                    // suit centered
                    g2.setFont(g2.getFont().deriveFont(28f));
                    g2.drawString(suit, W/2-8, H/2+12);
                    // bottom-right rank (mirror)
                    g2.setFont(g2.getFont().deriveFont(Font.BOLD, 16f));
                    int tw = fm.stringWidth(rank);
                    g2.drawString(rank, W - 8 - tw, H - 8);
                } else {
                    // card back
                    Color back = NIGHT_MODE ? new Color(20, 30, 40) : new Color(10, 94, 156);
                    Color dot = NIGHT_MODE ? new Color(200, 200, 200, 160) : Color.WHITE;
                    g2.setColor(back);
                    g2.fillRoundRect(2, 2, W-4, H-4, 12, 12);
                    g2.setColor(dot);
                    for (int y=10;y<H-10;y+=8) for (int x=8;x<W-12;x+=8) g2.fillRect(x,y,3,3);
                }

            } finally { g2.dispose(); }
        }
    }

    /** Panel that lays out cards with overlap (fanned horizontally). */
    static class CardStackPanel extends JComponent {
        private static final int CARD_W = 72;
        private static final int CARD_H = 96;
        private static final int OVERLAP = 36;
        CardStackPanel() { setLayout(null); setPreferredSize(new Dimension(CARD_W + OVERLAP*4, CARD_H + 8)); setOpaque(false); }
        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                // draw felt background behind the card stack
                if (FELT_TEXTURE != null) {
                    g2.setPaint(FELT_TEXTURE);
                    int arc = 12;
                    g2.fillRoundRect(0, 0, getWidth(), getHeight(), arc, arc);
                } else {
                    g2.setColor(new Color(8, 120, 40));
                    g2.fillRect(0,0,getWidth(), getHeight());
                }
            } finally { g2.dispose(); }
        }
        void addCardView(CardView v) {
            int n = getComponentCount();
            int x = n * (CARD_W - OVERLAP);
            v.setBounds(x, 4, CARD_W, CARD_H);
            add(v, Integer.valueOf(n));
            revalidate(); repaint();
        }
        void clear() { removeAll(); revalidate(); repaint(); }
    }

    /** Full-screen overlay component that draws text and an optional backdrop and supports fade via overlayAlpha. */
    class OverlayPanel extends JComponent {
        private String overlayText = "";
        private Color overlayBg = new Color(0, 0, 0);
        private Color overlayFg = Color.WHITE;

        void setOverlayText(String t) { overlayText = (t == null) ? "" : t; }
        void setOverlayColors(Color bg, Color fg) { if (bg != null) overlayBg = bg; if (fg != null) overlayFg = fg; }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                int w = getWidth(), h = getHeight();
                String txt = overlayText == null ? "" : overlayText;
                boolean isBust = txt.equalsIgnoreCase("BUST");
                boolean isBlackjack = txt.toUpperCase().contains("BLACKJACK");
                boolean isPush = txt.equalsIgnoreCase("PUSH");
                boolean isWin = txt.equalsIgnoreCase("WIN");
                boolean isLose = txt.equalsIgnoreCase("LOSE");
                boolean isFold = txt.equalsIgnoreCase("FOLD");
                boolean isBankrupt = txt.equalsIgnoreCase("BANKRUPT");
                if (isBust || isBlackjack || isPush || isWin || isLose || isFold || isBankrupt) {
                    // draw a semi-transparent rounded rectangle behind the text
                    Font font = new Font("Courier New", Font.BOLD, 72);
                    g2.setFont(font);
                    FontMetrics fm = g2.getFontMetrics();
                    int tw = fm.stringWidth(txt);
                    int th = fm.getHeight();
                    int tx = (w - tw) / 2;
                    int ty = (h / 2) - (th / 2) + fm.getAscent();
                    int pad = 30;
                    int rx = tx - pad;
                    int ry = ty - fm.getAscent() - pad;
                    int rw = tw + pad * 2;
                    int rh = th + pad * 2;
                    // background rectangle with alpha proportional to overlayAlpha
                    int bgAlpha = Math.min(255, Math.max(0, (int)(overlayAlpha * 0.6f * 255)));
                    // compute flashing phase (faster) only used for blackjack
                    long now = System.currentTimeMillis();
                    int period = 120; // faster ms per phase
                    boolean phase = ((now / period) % 2) == 0;
                    if (isBlackjack) {
                        // for blackjack flash backdrop between semi-transparent black and white
                        Color backBlack = new Color(0, 0, 0, bgAlpha);
                        Color backWhite = new Color(255, 255, 255, bgAlpha);
                        g2.setColor(phase ? backBlack : backWhite);
                    } else {
                        // default backdrop is semi-transparent black (also for WIN and PUSH)
                        g2.setColor(new Color(0, 0, 0, bgAlpha));
                    }
                    g2.fillRoundRect(rx, ry, rw, rh, 24, 24);
                    // draw the text with current alpha; red for bust/lose, flashing felt-green/light-gold for blackjack, white for push
                    int fgAlpha = Math.min(255, Math.max(0, (int)(overlayAlpha * 255)));
                    if (isBust || isLose || isFold) {
                        g2.setColor(new Color(255, 0, 0, fgAlpha));
                    } else if (isBlackjack) {
                        // flash between felt green and a lighter gold to celebrate blackjack
                        Color feltGreen = new Color(8, 120, 40, fgAlpha);
                        Color lightGold = new Color(255, 223, 93, fgAlpha); // lighter gold tone
                        g2.setColor(phase ? feltGreen : lightGold);
                    } else if (isBankrupt) {
                        // bankrupt uses a stern red text on dark backdrop
                        g2.setColor(new Color(220, 80, 80, fgAlpha));
                    } else if (isWin) {
                        // instant-win uses solid light-gold text (no flashing)
                        Color lightGold = new Color(255, 223, 93, fgAlpha);
                        g2.setColor(lightGold);
                    } else {
                        // push
                        g2.setColor(new Color(255, 255, 255, fgAlpha));
                    }
                    g2.drawString(txt, tx, ty);
                } else {
                    // draw a full-screen tinted background
                    int bgAlpha = Math.min(255, Math.max(0, (int)(overlayAlpha * 0.8f * 255)));
                    Color bg = new Color(overlayBg.getRed(), overlayBg.getGreen(), overlayBg.getBlue(), bgAlpha);
                    g2.setColor(bg);
                    g2.fillRect(0, 0, w, h);
                    // text
                    Font font = new Font("Courier New", Font.BOLD, 56);
                    g2.setFont(font);
                    FontMetrics fm = g2.getFontMetrics();
                    int tw = fm.stringWidth(txt);
                    int ty = (h / 2) - (fm.getHeight() / 2) + fm.getAscent();
                    int fgAlpha = Math.min(255, Math.max(0, (int)(overlayAlpha * 255)));
                    g2.setColor(new Color(overlayFg.getRed(), overlayFg.getGreen(), overlayFg.getBlue(), fgAlpha));
                    g2.drawString(txt, (w - tw) / 2, ty);
                }
            } finally {
                g2.dispose();
            }
        }
    }

    /** Panel that paints a felt-like green table texture for the whole background. */
    static class FeltPanel extends JPanel {
        // velvet red for night mode: deeper, richer tone; otherwise classic green
        private final Color base = (NIGHT_MODE ? new Color(150, 15, 25) : new Color(8, 120, 40));
        FeltPanel() { setOpaque(true); }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                if (FELT_TEXTURE != null) g2.setPaint(FELT_TEXTURE);
                else g2.setColor(base);
                g2.fillRect(0,0,getWidth(), getHeight());
            } finally { g2.dispose(); }
        }
    }

    // create a small, tiled felt texture
    private static TexturePaint createFeltTexture() {
        try {
            int s = 32;
            BufferedImage img = new BufferedImage(s, s, BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = img.createGraphics();
            try {
                // velvet red felt when night mode requested
                Color base = NIGHT_MODE ? new Color(150,15,25) : new Color(8, 120, 40);
                g.setColor(base);
                g.fillRect(0,0,s,s);
                // subtle flecks: lighter desaturated reds for velvet look in night mode
                g.setColor(NIGHT_MODE ? new Color(200,60,60,36) : new Color(20,160,60,40));
                for (int i=0;i<18;i++) {
                    int x = (int)(Math.random()*s);
                    int y = (int)(Math.random()*s);
                    int r = 1 + (int)(Math.random()*3);
                    g.fillOval(x,y,r,r);
                }
                // diagonal weave lines
                g.setColor(new Color(0,0,0,12));
                for (int i=-s;i<s*2;i+=6) g.drawLine(i,0,i+s,s);
            } finally { g.dispose(); }
            return new TexturePaint(img, new Rectangle(0,0,img.getWidth(), img.getHeight()));
        } catch (Throwable t) { return null; }
    }

    public static void main(String[] args) {
        EventQueue.invokeLater(() -> {
            BlackJack gui = new BlackJack(args);
            gui.setVisible(true);
            // If starting bankroll is zero or negative, show the bankrupt overlay/prompt immediately
            if (gui.bankroll <= 0.0) {
                // schedule after visible so layered pane bounds are available
                SwingUtilities.invokeLater(() -> gui.showBankruptOverlay());
            }
        });
    }
}