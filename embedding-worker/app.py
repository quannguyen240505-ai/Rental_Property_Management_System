import os
from collections.abc import Callable
from contextlib import asynccontextmanager
from typing import Annotated

from fastapi import FastAPI, HTTPException, Request
from pydantic import BaseModel, StringConstraints

from embedding import DIMENSION, Embedder, EmbeddingInputError, EmbeddingType


class EmbedRequest(BaseModel):
    text: Annotated[str, StringConstraints(strip_whitespace=True, min_length=1, max_length=8192)]
    type: EmbeddingType


class EmbedResponse(BaseModel):
    dimension: int
    embedding: list[float]


def create_app(load_embedder: Callable[[], Embedder] = Embedder.load) -> FastAPI:
    @asynccontextmanager
    async def lifespan(app: FastAPI):
        app.state.embedder = load_embedder()
        yield

    app = FastAPI(lifespan=lifespan)

    @app.get("/health")
    def health():
        return {"status": "UP"}

    @app.post("/embed")
    def embed(body: EmbedRequest, request: Request) -> EmbedResponse:
        try:
            vector = request.app.state.embedder.embed(body.text, body.type)
        except EmbeddingInputError as error:
            raise HTTPException(status_code=422, detail=str(error)) from error
        return EmbedResponse(dimension=DIMENSION, embedding=vector)

    return app


app = create_app()


if __name__ == "__main__":
    import uvicorn

    uvicorn.run(app, host="127.0.0.1", port=int(os.getenv("EMBEDDING_PORT", "8001")), limit_concurrency=8)
