CHUNK_SIZE = 384
CHUNK_OVERLAP = 64
STRIDE = CHUNK_SIZE - CHUNK_OVERLAP


def chunk_markdown(text: str, tokenizer) -> list[str]:
    if not text.strip():
        return []

    # Slice the original Markdown so Vietnamese text and line breaks survive tokenization.
    offsets = tokenizer(
        text, add_special_tokens=False, truncation=False, return_offsets_mapping=True, verbose=False
    )["offset_mapping"]
    chunks = []
    for start in range(0, len(offsets), STRIDE):
        end = min(start + CHUNK_SIZE, len(offsets))
        content = text[offsets[start][0]:offsets[end - 1][1]].strip()
        if content:
            chunks.append(content)
        if end == len(offsets):
            break
    return chunks
