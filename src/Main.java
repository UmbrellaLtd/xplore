import javax.swing.SwingUtilities;
import xplore.DiskExplorer;

public class Main {

  public static void main(String[] args) {
    SwingUtilities.invokeLater(() -> new DiskExplorer().setVisible(true));
  }
}
