# Built-in graph nodes

## Combine ranked searches in KnowledgeRetrievalNode

A keyword search might rank a product code highly, while a vector search favors a
paraphrase of the question. If the indexes cover the same chunks, combine their
rankings without comparing their raw scores or calling another model.

```java
import com.alibaba.cloud.ai.graph.node.KnowledgeRetrievalNode;
import com.alibaba.cloud.ai.graph.node.retrieval.ReciprocalRankFusionDocumentRetriever;
import org.springframework.ai.rag.retrieval.search.DocumentRetriever;

// keyword and vector are independently configured DocumentRetriever instances.
DocumentRetriever hybrid = ReciprocalRankFusionDocumentRetriever.builder()
    .retriever(keyword)
    .retriever(vector)
    .rankConstant(60)
    .topK(5)
    .build();

KnowledgeRetrievalNode retrieve = KnowledgeRetrievalNode.builder()
    .inputKey("question")
    .documentRetriever(hybrid)
    .outputKey("evidence")
    .augmentPrompt(false)
    .build();
```

For each source, a chunk earns `weight / (rankConstant + rank)` at its first
one-based position. With the default weight of 1 and rank constant of 60,
rankings `[A, B]` and `[C, B]` put B first (2/62), followed by A and C (1/61
each, in encounter order). Use `.retriever(vector, 2.0)` to give one source
twice the weight.

- Assign stable, shared **chunk IDs** across indexes. Different IDs for the same
  chunk will not match. For a repeated ID the first document is returned as-is,
  including citation metadata and the source score. Its score is not the fusion score.
- Configure filters and candidate depth on each source. The fusion limit (default 4)
  applies to the combined list before optional node reranking. Keep the node's own
  vector search options unset when supplying a retriever.
- Sources are called sequentially with the original query. An empty list contributes
  no votes. A source exception propagates instead of silently dropping that source.
