"""Export the English ESCI products, queries and judgments as tab-separated files.

Needs pandas and pyarrow, and the two parquet files from
https://github.com/amazon-science/esci-data (Apache-2.0).
"""

import argparse
from pathlib import Path

import numpy as np
import pandas as pd

GAINS = {"E": 1.0, "S": 0.1, "C": 0.01, "I": 0.0}


def clean(text: pd.Series) -> pd.Series:
    return text.fillna("").str.replace(r"[\t\r\n]+", " ", regex=True)


def write(frame: pd.DataFrame, path: Path) -> None:
    path.write_text("".join("\t".join(map(str, row)) + "\n" for row in frame.itertuples(index=False)), encoding="utf-8", newline="\n")
    print(path, len(frame))


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("source", type=Path, help="folder with the parquet files")
    parser.add_argument("--out", type=Path, default=Path("data/esci"))
    args = parser.parse_args()
    args.out.mkdir(parents=True, exist_ok=True)

    products = pd.read_parquet(args.source / "shopping_queries_dataset_products.parquet",
                               columns=["product_id", "product_title", "product_locale"])
    products = products[products.product_locale == "us"]
    write(pd.DataFrame({"id": products.product_id, "title": clean(products.product_title)}), args.out / "products.tsv")

    examples = pd.read_parquet(args.source / "shopping_queries_dataset_examples.parquet")
    examples = examples[(examples.product_locale == "us") & (examples.small_version == 1)]
    train = examples[examples.split == "train"]
    chosen = np.random.default_rng(0).choice(np.sort(train.query_id.unique()), size=2000, replace=False)
    # The ranking model learned from most "dev" queries. These 2,000 were held out from its training:
    # the same rule as split_train_dev in github.com/Stwu23/product-search-ranking.
    text = train["query"].str.lower().str.strip()
    held_out = set(np.random.default_rng(42).choice(np.sort(text.unique()), size=2000, replace=False))
    # Choices about text processing are made on "dev", choices about reranking on "heldout".
    # "test" is only for the final comparison.
    for name, part in [("dev", train[train.query_id.isin(chosen)]), ("heldout", train[text.isin(held_out)]), ("test", examples[examples.split == "test"])]:
        queries = part.drop_duplicates("query_id")
        write(pd.DataFrame({"id": queries.query_id, "text": clean(queries["query"])}), args.out / f"{name}-queries.tsv")
        write(pd.DataFrame({"query": part.query_id, "product": part.product_id, "gain": part.esci_label.map(GAINS)}),
              args.out / f"{name}-judgments.tsv")


if __name__ == "__main__":
    main()
