package life.spf;

import java.awt.GraphicsEnvironment;
import java.util.concurrent.FutureTask;
import javax.swing.JDialog;
import javax.swing.JFileChooser;
import javax.swing.SwingUtilities;

final class WorkspaceFolderPicker {
    private WorkspaceFolderPicker() {}

    static String choose() throws Exception {
        if (GraphicsEnvironment.isHeadless()) {
            throw new IllegalStateException("当前运行环境无法打开文件夹选择窗口");
        }
        var selection = new FutureTask<String>(() -> {
            var owner = new JDialog();
            owner.setAlwaysOnTop(true);
            try {
                var chooser = new JFileChooser();
                chooser.setDialogTitle("选择 LifeTwin 工作区文件夹");
                chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
                return chooser.showDialog(owner, "选择文件夹") == JFileChooser.APPROVE_OPTION
                    ? chooser.getSelectedFile().getAbsolutePath() : null;
            } finally {
                owner.dispose();
            }
        });
        SwingUtilities.invokeLater(selection);
        return selection.get();
    }
}
