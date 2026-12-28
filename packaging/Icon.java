import java.awt.*;
import java.awt.geom.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import javax.imageio.ImageIO;

/** Draw the scaled launcher mark for Windows, macOS and the desktop tray. */
public class Icon {
    static void paint(Graphics2D g, double x, double y, int fill, int line, double... points) {
        Path2D.Double p = new Path2D.Double();
        p.moveTo(x, y);
        for (int i=0; i<points.length; i+=2) {
            if (Double.isNaN(points[i])) {
                p.quadTo(points[i+1],points[i+2],points[i+3],points[i+4]);
                i+=3;
            } else p.lineTo(points[i],points[i+1]);
        }
        p.closePath();
        g.setColor(new Color(fill));
        g.fill(p);
        g.setColor(new Color(line));
        g.draw(p);
    }

    public static void main(String[] args) throws IOException {
        Files.createDirectories(Path.of("build"));
        int[] sizes = {16, 24, 32, 48, 64, 128, 256, 512, 1024};
        var icoSizes = new ArrayList<byte[]>();
        double q = Double.NaN;
        int crust = 0xd74e0e;
        for (int size : sizes) {
            BufferedImage b = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = b.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.scale(size/52., size/52.);
            g.setColor(new Color(0xfff5e5));
            g.fill(new RoundRectangle2D.Double(1,1,50,50,12,12));
            g.translate(4,5);
            g.setStroke(new BasicStroke(2, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            paint(g,3,23.5,0xff7833,crust, 30,12,41,21,41,26,q,41,28,38.8,29.2,18.8,38.2,q,16,39.6,13.8,37.7,4.8,31.2,q,3,30,3,28);
            paint(g,4.2,21,0xfbf7e7,crust,29.2,10,40.2,19,q,42.5,21,39.7,22.5,18.5,32,q,16,33.2,13.5,31.5,3.7,24.5,q,1.5,22,4.2,21);
            paint(g,3,16,0x79a447,0x648e37,40,13,40.8,16.5,q,41,19,38,19.6,q,36,20,35.3,21.5,q,34,23.5,31,23,q,29.5,23,28.3,24.5,q,27,27,24,26.5,q,22,26,21.3,27.5,q,18,31,14.3,28.5,q,13,27.5,11,27.3,q,9,27,8.3,25,q,7,23,4.5,22.5,q,2,22,2.5,20);
            paint(g,3.7,13.4,0xffb949,crust,25.2,3.4,q,27.5,2.2,30,3.9,39.7,10.7,q,43,14,39.2,16.2,18.5,25.5,q,16,26.6,13.5,25,3.5,18,q,1,16,3.7,13.4);
            g.setColor(new Color(0xfff5cd));
            for (double[] xy : new double[][]{{13.5,15},{20.5,16},{23,10},{29,12}})
                g.draw(new Line2D.Double(xy[0],xy[1],xy[0]+1.5,xy[1]-.7));
            g.dispose();
            var bytes = new ByteArrayOutputStream();
            ImageIO.write(b,"png",bytes);
            Files.write(Path.of("build/icon-"+size+".png"),bytes.toByteArray());
            if (size <= 256) icoSizes.add(bytes.toByteArray());
        }
        int offset = 6 + 16 * icoSizes.size();
        var header = ByteBuffer.allocate(offset).order(ByteOrder.LITTLE_ENDIAN);
        header.putShort((short)0).putShort((short)1).putShort((short)icoSizes.size());
        for (int i=0; i<icoSizes.size(); i++) {
            int length=icoSizes.get(i).length;
            header.put((byte)sizes[i]).put((byte)sizes[i]).putShort((short)0)
                .putShort((short)1).putShort((short)32).putInt(length).putInt(offset);
            offset += length;
        }
        try (var file = Files.newOutputStream(Path.of("build/Sendwich.ico"))) {
            file.write(header.array());
            for (byte[] data : icoSizes) file.write(data);
        }
    }
}
