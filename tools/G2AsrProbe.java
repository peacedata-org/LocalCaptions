import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.lang.management.ManagementFactory;
import org.json.JSONObject;
import org.localcaptions.audio.DiagnosticAudio;
import org.localcaptions.core.*;
import org.localcaptions.ml.GigaAMV4Asr;

/** Host-only 50 ms replay on the eval runtime classpath. Private output, never stdout. */
public class G2AsrProbe {
    public static void main(String[] args) throws Exception {
        var os = (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
        var dir = Path.of(args[0]);
        int packet = args.length == 4 ? Integer.parseInt(args[3]) : 800;
        if (packet <= 0) throw new IllegalArgumentException("Expected positive packet size");
        try (var engine = new GigaAMV4Asr(new File(args[1]), 1);
             var out = Files.newBufferedWriter(dir.resolve("hyp-" + args[2] + ".jsonl"))) {
            for (String name : Files.readAllLines(dir.resolve("list.txt"))) {
                var pcm = DiagnosticAudio.INSTANCE.readMono16kPcmWav(dir.resolve(name).toFile());
                engine.start("probe");
                var text = new StringJoiner(" ");
                long cpu = os.getProcessCpuTime(), start = System.nanoTime();
                var costs = new ArrayList<Double>();
                for (int i = 0; i < pcm.length; i += packet) {
                    var chunk = new AudioChunk("probe", i, 16000, Arrays.copyOfRange(pcm, i, Math.min(i+packet, pcm.length)));
                    long before = System.nanoTime();
                    for (var r : engine.acceptAudio(chunk)) if (r.isFinal()) text.add(r.getText());
                    costs.add((System.nanoTime() - before) / 1e6);
                }
                for (var r : engine.flush()) if (r.isFinal()) text.add(r.getText());
                double seconds = (System.nanoTime() - start) / 1e9;
                costs.sort(null);
                out.write(new JSONObject().put("id", name).put("text", text.toString())
                    .put("wall", seconds).put("cpu", (os.getProcessCpuTime()-cpu)/1e9)
                    .put("packetP95", costs.get(costs.size()*95/100)).toString());
                out.newLine();
                out.flush();
            }
        }
    }
}
