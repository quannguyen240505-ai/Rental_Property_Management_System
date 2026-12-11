import re

import pytest


class FakeTokenizer:
    def __call__(self, text, *, add_special_tokens, truncation, return_offsets_mapping=False, verbose=False):
        assert not truncation
        offsets = [token.span() for token in re.finditer(r"\S+", text)]
        size = len(offsets) + (2 if add_special_tokens else 0)
        return {"input_ids": list(range(size)), "offset_mapping": offsets}


class FakeModel:
    def __init__(self):
        self.tokenizer = FakeTokenizer()
        self.calls = []
        self.vector = [0.6, 0.8] + [0.0] * 382

    def encode(self, text, *, normalize_embeddings, show_progress_bar):
        assert normalize_embeddings and not show_progress_bar
        self.calls.append(text)
        return self.vector


@pytest.fixture
def fake_model():
    return FakeModel()
