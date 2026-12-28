package app.sendwich;

import java.awt.*;
import java.io.*;
import java.net.URI;
import java.nio.file.*;
import java.util.concurrent.FutureTask;
import javax.imageio.ImageIO;
import javax.swing.*;

public final class DesktopApp {
    private static Control control;

    public static void main(String[] args) throws Exception {
        boolean drives = args.length == 3 && args[1].equals("--share-drives") && Startup.validSelection(args[2]);
        if ((args.length == 1 && (args[0].equals("--enable-startup") || args[0].equals("--disable-startup")))
                || (drives && args[0].equals("--enable-startup"))) {
            try {
                if (drives) new DesktopTailAccess().validateSelection(args[2]);
                Startup.setEnabled(args[0].equals("--enable-startup"), drives ? args[2] : "");
            }
            catch (IOException e) {
                System.err.println(e.getMessage());
                System.exit(1);
            }
            return;
        }
        boolean background = (args.length == 1 || drives) && args[0].equals("--background");
        if (drives && (!background || !Startup.supported() || !args[2].equals(Startup.device())))
            throw new IOException("로그인 시 자동 공유 설정과 일치하지 않습니다.");
        boolean noBrowser = false;
        Path folder = null;
        for (int i = 0; !background && i < args.length; i++) {
            if (args[i].equals("--no-browser")) noBrowser = true;
            else if (args[i].equals("--folder") && i+1 < args.length) folder = Path.of(args[++i]);
            else throw new IllegalArgumentException("Sendwich [--no-browser] [--folder <directory>] | --background [--share-drives ID] | --enable-startup [--share-drives ID] | --disable-startup");
        }
        control = new Control(folder, () -> System.exit(0), DriveStore::local, null, DeviceBook.local());
        Runtime.getRuntime().addShutdownHook(new Thread(control::close));
        if (noBrowser || (GraphicsEnvironment.isHeadless() && !background)) {
            if (!background) System.out.println(control.url);
            return;
        }
        if (Startup.supported() && folder == null) {
            try {
                WinInstance instance = WinInstance.acquire(background, () -> SwingUtilities.invokeLater(DesktopApp::browse));
                if (instance == null) {
                    System.exit(0);
                    return;
                }
                Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                    try { instance.close(); } catch (IOException ignored) {}
                }));
            } catch (IOException e) {
                if (!background) JOptionPane.showMessageDialog(null, e.getMessage(), "센드위치", JOptionPane.ERROR_MESSAGE);
                System.exit(1);
                return;
            }
        }
        if (!GraphicsEnvironment.isHeadless()) SwingUtilities.invokeLater(() -> {
            try { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()); }
            catch (Exception ignored) {}
            if (Startup.MAC && Desktop.isDesktopSupported()) {
                try {
                    Desktop.getDesktop().addAppEventListener(
                        (java.awt.desktop.AppReopenedListener) e -> browse());
                } catch (UnsupportedOperationException ignored) {}
            }
            placeControls(background, 0);
            if (!background) browse();
        });
        // Acquire the per-user instance lock before opening any drive or transfer port.
        if (drives) control.beginAutomatic(args[2], 47821);
    }

    private static void browse() {
        try {
            Desktop.getDesktop().browse(URI.create(control.url));
        } catch (Exception e) {
            JTextField field = new JTextField(control.url, 44);
            field.setEditable(false);
            JOptionPane.showMessageDialog(null, new Object[]{"아래 주소를 이 컴퓨터의 브라우저에 붙여 넣으세요.", field},
                "센드위치", JOptionPane.INFORMATION_MESSAGE);
        }
    }

    private static CheckboxMenuItem startupSetting() {
        CheckboxMenuItem setting = new CheckboxMenuItem(Startup.platform() + " 로그인 시 자동 실행");
        setting.setEnabled(false);
        new Thread(() -> Startup.onChange(enabled -> SwingUtilities.invokeLater(() -> {
            setting.setState(enabled);
            setting.setEnabled(true);
        })), "Sendwich read startup").start();
        setting.addItemListener(e -> {
            boolean requested = setting.getState();
            setting.setEnabled(false);
            new Thread(() -> {
                try { control.configureStartup(requested, ""); }
                catch (IOException error) {
                    boolean current = Startup.enabled();
                    SwingUtilities.invokeLater(() -> {
                        setting.setState(current);
                        setting.setEnabled(true);
                        JOptionPane.showMessageDialog(null, error.getMessage(), "센드위치", JOptionPane.ERROR_MESSAGE);
                    });
                }
            }, "Sendwich update startup").start();
        });
        return setting;
    }

    private static void placeControls(boolean background, int attempt) {
        if (SystemTray.isSupported()) {
            try (InputStream stream = DesktopApp.class.getResourceAsStream("/icon-64.png")) {
                PopupMenu menu = new PopupMenu();
                MenuItem open = new MenuItem("센드위치 열기");
                open.addActionListener(e -> browse());
                MenuItem exit = new MenuItem("공유 중지 및 종료");
                exit.addActionListener(e -> System.exit(0));
                menu.add(open);
                MenuItem stop = new MenuItem("현재 공유 중지");
                stop.setEnabled(false);
                stop.addActionListener(e -> new Thread(control::stop, "Sendwich stop sharing").start());
                menu.add(stop);
                if (Startup.supported()) menu.add(startupSetting());
                menu.addSeparator();
                menu.add(exit);
                TrayIcon icon = new TrayIcon(ImageIO.read(stream), "센드위치", menu);
                icon.setImageAutoSize(true);
                icon.addActionListener(e -> browse());
                SystemTray.getSystemTray().add(icon);
                control.onChange(() -> {
                    String status = control.trayStatus();
                    boolean active = control.sharingOrPending();
                    SwingUtilities.invokeLater(() -> {
                        icon.setToolTip(status);
                        stop.setEnabled(active);
                    });
                });
                return;
            } catch (Exception ignored) {}
        }
        if (background) {
            // Explorer may still be starting when Windows invokes the Run entry.
            if (attempt < 15) {
                Timer retry = new Timer(2000, e -> placeControls(true, attempt + 1));
                retry.setRepeats(false);
                retry.start();
            }
            return;
        }
        JFrame window = new JFrame("센드위치");
        window.setDefaultCloseOperation(WindowConstants.EXIT_ON_CLOSE);
        JPanel panel = new JPanel();
        panel.setBorder(BorderFactory.createEmptyBorder(18,18,18,18));
        JButton open = new JButton("파일 관리 화면 열기");
        open.addActionListener(e -> browse());
        JButton exit = new JButton("공유 중지 및 종료");
        exit.addActionListener(e -> System.exit(0));
        panel.add(open);
        panel.add(exit);
        window.add(panel);
        window.pack();
        window.setLocationRelativeTo(null);
        window.setVisible(true);
    }

    static Path pick(Path previous) throws IOException {
        if (GraphicsEnvironment.isHeadless()) throw new IOException("화면이 있는 환경에서 실행하세요.");
        FutureTask<Path> picker = new FutureTask<>(() -> {
            if (System.getProperty("os.name").startsWith("Mac")) {
                System.setProperty("apple.awt.fileDialogForDirectories", "true");
                FileDialog dialog = new FileDialog((Frame)null, "공유할 폴더 선택", FileDialog.LOAD);
                try {
                    dialog.setAlwaysOnTop(true);
                    if (previous != null) dialog.setDirectory(previous.toString());
                    dialog.setVisible(true);
                    return dialog.getFile() == null ? null : Path.of(dialog.getDirectory(), dialog.getFile());
                } finally { dialog.dispose(); }
            }
            JFileChooser dialog = new JFileChooser(previous == null ? null : previous.toFile()) {
                @Override protected JDialog createDialog(Component parent) {
                    JDialog d = super.createDialog(parent);
                    d.setAlwaysOnTop(true);
                    return d;
                }
            };
            dialog.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
            dialog.setAcceptAllFileFilterUsed(false);
            dialog.setDialogTitle("공유할 폴더 선택");
            return dialog.showDialog(null, "폴더 선택") == JFileChooser.APPROVE_OPTION
                ? dialog.getSelectedFile().toPath() : null;
        });
        SwingUtilities.invokeLater(picker);
        try { return picker.get(); }
        catch (Exception e) { throw new IOException("폴더 선택 창을 열 수 없습니다.", e); }
    }
}
