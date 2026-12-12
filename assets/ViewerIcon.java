import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.*;
import java.util.Base64;
import javax.imageio.ImageIO;

/** Run java assets/ViewerIcon.java from the checkout after replacing the logo.
 * Embed one small icon so exported maps don't require a branding asset server. */
class ViewerIcon {
    public static void main(String[] args)throws IOException {
        BufferedImage logo=ImageIO.read(new File("assets/maimap.png"));
        // The emblem occupies the upper 920px square on the 1254px artboard.
        int size=logo.getWidth()*920/1254;
        BufferedImage mark=logo.getSubimage((logo.getWidth()-size)/2,logo.getHeight()*68/1254,size,size);
        BufferedImage icon=new BufferedImage(80,80,BufferedImage.TYPE_INT_RGB);
        Graphics2D g=icon.createGraphics();
        try{g.drawImage(mark.getScaledInstance(80,80,Image.SCALE_AREA_AVERAGING),0,0,null);}
        finally{g.dispose();}
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        ImageIO.write(icon,"png",out);
        Path template=Paths.get("viewer.html");
        String html=Files.readString(template);
        String src="data:image/png;base64,"+Base64.getEncoder().encodeToString(out.toByteArray());
        Files.writeString(template,html.replaceFirst("(<img class=\"mark\" src=\")[^\"]*", "$1"+src));
    }
}
