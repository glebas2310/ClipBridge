import com.google.zxing.*;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import javax.imageio.ImageIO;
import java.io.File;
import java.util.Map;

/** Decode an off-screen WPF rendering with the same ZXing core used by Android. */
class DecodeQr {
    public static void main(String[] args) throws Exception {
        var image = ImageIO.read(new File(args[0]));
        int w = image.getWidth(), h = image.getHeight();
        var bitmap = new BinaryBitmap(new HybridBinarizer(new RGBLuminanceSource(
            w, h, image.getRGB(0, 0, w, h, null, 0, w))));
        var text = new QRCodeReader().decode(bitmap, Map.of(DecodeHintType.TRY_HARDER, true)).getText();
        if (!text.matches("clipbridge://pair\\?v=1&ip=[0-9.]+&port=45731&pin=[a-f0-9]{64}"))
            throw new IllegalStateException("Invalid QR parameters");
        System.out.println("PASS Windows QR decoded by Android's ZXing core");
    }
}
