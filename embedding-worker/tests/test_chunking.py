import pytest

from chunking import CHUNK_OVERLAP, CHUNK_SIZE, STRIDE, chunk_markdown


@pytest.mark.parametrize(("size", "expected_lengths"), [
    (0, []), (13, [13]), (384, [384]), (385, [384, 65]),
    (704, [384, 384]), (705, [384, 384, 65]), (1200, [384, 384, 384, 240]),
])
def test_sliding_windows_without_overlap_only_tail(fake_model, size, expected_lengths):
    tokens = [f"token{i}" for i in range(size)]
    chunks = [chunk.split() for chunk in chunk_markdown(" ".join(tokens), fake_model.tokenizer)]

    assert (CHUNK_SIZE, CHUNK_OVERLAP, STRIDE) == (384, 64, 320)
    assert [len(chunk) for chunk in chunks] == expected_lengths
    for index, chunk in enumerate(chunks):
        start = index * STRIDE
        assert chunk == tokens[start:start + CHUNK_SIZE]
    for left, right in zip(chunks, chunks[1:]):
        assert left[-CHUNK_OVERLAP:] == right[:CHUNK_OVERLAP]


def test_preserves_markdown_and_skips_blank_content(fake_model):
    text = "# Điều kiện thuê\n\n- Xem phòng.\n- Ký hợp đồng."
    assert chunk_markdown(text, fake_model.tokenizer) == [text]
    assert chunk_markdown("\n  \t\n", fake_model.tokenizer) == []
