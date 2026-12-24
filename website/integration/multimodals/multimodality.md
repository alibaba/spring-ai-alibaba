# Multimodality API

| 业务需求 | 使用的接口 | 接入示例 |
| --- | --- | --- |
| 给发票图片、PDF、音频或视频提问 | 选择支持相应媒体输入的 `ChatModel`，通过 `Media` 附加媒体 | [DashScope](../chatmodels/dashScope.md#multimodal) · [OpenAI Responses](../chatmodels/openai-responses.md) · [Google GenAI Chat](../chatmodels/more/google-genai-chat.md) |
| 独立生成图片、编辑图片或生成视频 | 使用提供方的图像或视频适配器 | [图像生成](image/imageclient.md) · [百炼图像与视频](dashscope-multimodal.md) · [Google GenAI](google-genai.md) |
| 文字转语音、音频转文字 | 使用 `TextToSpeechModel` 或 `TranscriptionModel` | [语音合成](audio/speech.md) · [音频转录](audio/transcriptions.md) |
| 在 Agent 或 Graph 中交付媒体文件 | 工具产生媒体后保存为制品，将可访问的标识或地址交给用户 | [框架多模态与制品](/docs/frameworks/multimodality) |

## Spring AI Multimodality

以下示例使用支持图像输入的模型。将 `invoice.png` 放到应用 classpath，或提供模型服务能够访问的 URI。MIME 类型应与文件内容一致。

```java
import org.springframework.core.io.ClassPathResource;
import org.springframework.util.MimeTypeUtils;

var image = new ClassPathResource("invoice.png");
var response = chatClient.prompt()
    .user(user -> user.text("读出发票抬头和金额。")
        .media(MimeTypeUtils.IMAGE_PNG, image))
    .call()
    .chatResponse();
var message = response.getResult().getOutput();
System.out.println(message.getText());
```

用 `message.getMedia()` 读取聊天模型返回的媒体，用 `getParts()` 读取保有顺序的文本、媒体、推理和工具片段。生成的媒体是否出现在聊天响应里取决于模型和协议。只需上传或下载制品时，使用各媒体适配器的响应类型。升级已有应用时，检查看图、读附件和下一轮对话是否保留全部消息片段。 [Spring AI 2.1 Message Parts](https://docs.spring.io/spring-ai/reference/api/chatmodel.html#message-parts)
