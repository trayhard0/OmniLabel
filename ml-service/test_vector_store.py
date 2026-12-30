"""Run from ml-service/: python -m unittest"""

import tempfile
import unittest
from pathlib import Path

import numpy as np

import embedder
from vector_store import VectorStore


class FakeModel:
    def __init__(self):
        self.seen = []

    def __call__(self, texts):
        self.seen.extend(texts)
        return np.array([[len(t), sum(map(ord, t))] for t in texts], dtype=np.float32)


class VectorStoreTest(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        self.path = Path(self.dir.name) / "new" / "vectors.db"
        self.store = VectorStore(self.path, "model-a")
        self.model = FakeModel()

    def tearDown(self):
        self.store.close()
        self.dir.cleanup()

    def test_each_text_is_computed_once_and_order_is_kept(self):
        first = self.store.encode(["bb", "a", "bb"], self.model)
        self.assertEqual(self.model.seen, ["bb", "a"])
        np.testing.assert_array_equal(first, FakeModel()(["bb", "a", "bb"]))
        again = self.store.encode(["a", "ccc", "bb"], self.model)
        self.assertEqual(self.model.seen, ["bb", "a", "ccc"])
        np.testing.assert_array_equal(again, FakeModel()(["a", "ccc", "bb"]))

    def test_survives_a_restart_but_not_a_model_change(self):
        self.store.encode(["a"], self.model)
        self.store.close()
        self.store = VectorStore(self.path, "model-a")
        self.store.encode(["a"], self.model)
        self.assertEqual(self.model.seen, ["a"])
        self.store.close()
        self.store = VectorStore(self.path, "model-b")
        self.store.encode(["a"], self.model)
        self.assertEqual(self.model.seen, ["a", "a"])

    def test_more_texts_than_one_query_holds(self):
        texts = [f"text {i}" for i in range(1201)]
        self.store.encode(texts, self.model)
        np.testing.assert_array_equal(self.store.encode(texts, self.model), FakeModel()(texts))
        self.assertEqual(len(self.model.seen), 1201)

    def test_clear_forgets_everything(self):
        self.store.encode(["a"], self.model)
        self.store.clear()
        self.store.encode(["a"], self.model)
        self.assertEqual(self.model.seen, ["a", "a"])

    def test_file_holds_no_readable_text(self):
        self.store.encode(["very private subject"], self.model)
        self.store.close()
        self.assertNotIn(b"private", self.path.read_bytes())
        self.store = VectorStore(self.path, "model-a")

    def test_broken_store_falls_back_to_the_model(self):
        real = embedder.get_embedder()
        want = real.encode(["hello", "world"])
        self.store.close()  # every query now fails
        embedder.use_store(self.store)
        try:
            np.testing.assert_allclose(real.encode(["hello", "world"]), want, atol=1e-6)
        finally:
            embedder.use_store(None)
            self.store = VectorStore(self.path, "model-a")


if __name__ == "__main__":
    unittest.main()
