import com.github.ideanovel.parser.HtmlTextExtractor;

import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

public class DebugExtract {
    public static void main(String[] args) throws Exception {
        System.setOut(new PrintStream(System.out, true, StandardCharsets.UTF_8));
        String html = new String(Files.readAllBytes(Paths.get(args[0])), StandardCharsets.UTF_8);
        String body = HtmlTextExtractor.extractBody(html);
        System.out.println("html len       = " + html.length());
        System.out.println("body len       = " + (body == null ? -1 : body.length()));
        System.out.println("body has qsbs  = " + (body != null && body.contains("qsbs.bb")));
        System.out.println("html qsbs cnt  = " + count(html, "qsbs.bb"));
        System.out.println("body qsbs cnt  = " + (body == null ? -1 : count(body, "qsbs.bb")));
        String text = HtmlTextExtractor.toText(html);
        System.out.println("text len       = " + text.length());

        // 反射调 private inlineJsBase64，确认 Base64 还原有没有生效
        java.lang.reflect.Method inline = HtmlTextExtractor.class
                .getDeclaredMethod("inlineJsBase64", String.class);
        inline.setAccessible(true);
        String recovered = (String) inline.invoke(null, body);
        System.out.println("recovered len  = " + (recovered == null ? -1 : recovered.length()));
        System.out.println("recovered <p>  = " + (recovered != null && recovered.contains("<p>")));
        System.out.println("recovered head = " + (recovered == null ? ""
                : recovered.substring(0, Math.min(100, recovered.length())).replace("\n", " ")));
        System.out.println("--- head ---");
        System.out.println(text.length() > 120 ? text.substring(0, 120) : text);
    }

    private static int count(String s, String sub) {
        int n = 0, i = 0;
        while ((i = s.indexOf(sub, i)) >= 0) {
            n++;
            i += sub.length();
        }
        return n;
    }
}
