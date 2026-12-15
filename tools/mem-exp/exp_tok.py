import re, unicodedata

class WordPiece:
    def __init__(self, vocab_path, max_len=512):
        self.vocab = {}
        with open(vocab_path, encoding="utf-8") as f:
            for i, line in enumerate(f):
                self.vocab[line.rstrip("\n")] = i
        self.max_len = max_len
        self.cls = self.vocab.get("[CLS]")
        self.sep = self.vocab.get("[SEP]")
        self.unk = self.vocab.get("[UNK]", 100)
        self.pad = self.vocab.get("[PAD]", 0)

    def _basic(self, text):
        text = unicodedata.normalize("NFD", str(text))
        text = "".join(c for c in text if unicodedata.category(c) != "Mn")
        text = text.lower()
        out = []
        for ch in text:
            if ch.isspace():
                out.append(" ")
            elif ord(ch) < 128 and (ch.isalnum() or ch in "-_.@/'\"#$%&*+=:;<>?\\^`{|}~"):
                out.append(ch)
            else:
                out.append(" " + ch + " ")
        return "".join(out)

    def _greedy(self, word):
        pieces, start = [], 0
        while start < len(word):
            end = len(word)
            cur = None
            while start < end:
                sub = word[start:end]
                if start > 0:
                    sub = "##" + sub
                if sub in self.vocab:
                    cur = sub
                    break
                end -= 1
            if cur is None:
                return [self.unk]
            pieces.append(self.vocab[cur])
            start = end
        return pieces

    def encode(self, text):
        ids = [self.cls]
        for w in self._basic(text).split(" "):
            if not w:
                continue
            ids.extend(self._greedy(w))
            if len(ids) >= self.max_len - 1:
                break
        ids = ids[: self.max_len - 1] + [self.sep]
        mask = [1] * len(ids)
        return ids, mask
