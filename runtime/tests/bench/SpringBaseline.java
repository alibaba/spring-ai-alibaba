import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;

import java.util.ArrayList;

/** Same Spring provider and fixed input as the Runtime measurements. */
public class SpringBaseline {
    public static void main(String[] args) {
        var model =
                OpenAiChatModel.builder()
                        .options(
                                OpenAiChatOptions.builder()
                                        .apiKey("local")
                                        .baseUrl(args[0] + "/v1")
                                        .model("fixture")
                                        .maxRetries(0)
                                        .build())
                        .build();
        var times = new ArrayList<Long>();
        for (int i = 0; i < Integer.parseInt(args[1]) + 3; i++) {
            long start = System.nanoTime();
            var answer = model.call(new Prompt("ping"));
            if (!"Hello".equals(answer.getResult().getOutput().getText()))
                throw new AssertionError("wrong reply");
            if (i >= 3) times.add((System.nanoTime() - start) / 1000);
        }
        System.out.println(times);
    }
}
