# Embeddings Model API

在建立知识索引时，使用 `EmbeddingModel` 将文档文本或所选模型支持的媒体编码为向量。搜索时使用同一模型和版本编码查询。向量维度相同的两个模型也可能产生不同的向量空间。切换模型时，为新模型建立索引并重新嵌入。

## API Overview

注入配置好的 Spring AI `EmbeddingModel`。下面的例子查看一段文本的向量维度，并将多段文本合并成一次嵌入请求。

```java
import java.util.List;

float[] vector = embeddingModel.embed("标准版设备享受 12 个月保修。");
System.out.println(vector.length);
List<float[]> vectors = embeddingModel.embed(List.of("退货范围", "退货申请步骤"));
```

如果应用还需要提供方返回的用量或请求选项，调用 `EmbeddingModel.call(EmbeddingRequest)` 并读取 `EmbeddingResponse`。读到模型请求维度后，与向量库中实际的索引维度核对。遇到超长文档时，在嵌入前按模型的最大输入长度切分。 [ETL 与切分](etl-pipeline.md)

## Available Implementations {#available-implementations}

| 知识源或部署环境 | 适配器 |
| --- | --- |
| 阿里云百炼 | [DashScope Embeddings](embeddings/dashscope-embeddings.md) |
| OpenAI 或兼容服务 | [OpenAI Embeddings](embeddings/openai-embeddings.md) |
| 本地 Ollama | [Ollama Embeddings](embeddings/ollama-embeddings.md) |
| Gemini Developer API 或 Vertex AI | [Google GenAI 文本](embeddings/google-genai-embeddings-text.md) · [Vertex AI 文本](embeddings/vertexai-embeddings-text.md) · [Vertex AI 多模态](embeddings/vertexai-embeddings-multimodal.md) |

如果向量已经由离线任务或外部服务生成，使用支持的后端写入 [预计算向量](vectordbs/precomputed-embeddings.md)。应用仍需记录向量来自哪个模型和版本，以便查询与索引保持一致。 [Spring AI Embeddings API](https://docs.spring.io/spring-ai/reference/api/embeddings.html)
