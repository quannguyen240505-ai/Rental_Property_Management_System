import os
from collections.abc import Callable
from contextlib import asynccontextmanager
from typing import Annotated, Literal

from fastapi import FastAPI, HTTPException, Request
from pydantic import BaseModel, ConfigDict, Field, StringConstraints

from embedding import DIMENSION, ROOM_MODEL_VERSION, Embedder, EmbeddingInputError, EmbeddingType


class EmbedRequest(BaseModel):
    text: Annotated[str, StringConstraints(strip_whitespace=True, min_length=1, max_length=8192)]
    type: EmbeddingType


class EmbedResponse(BaseModel):
    dimension: int
    embedding: list[float]


class RoomQuery(BaseModel):
    model_config = ConfigDict(extra="forbid")
    type: Literal["query"]
    text: Annotated[str, StringConstraints(strip_whitespace=True, min_length=1, max_length=200)]


class RoomPassage(BaseModel):
    model_config = ConfigDict(extra="forbid")
    type: Literal["passage"]
    title: Annotated[str, StringConstraints(min_length=1, max_length=192)]
    propertyName: Annotated[str, StringConstraints(min_length=1, max_length=192)]
    address: Annotated[str, StringConstraints(max_length=256)]
    code: Annotated[str, StringConstraints(min_length=1, max_length=64)]
    description: Annotated[str, StringConstraints(max_length=4096)]


class RoomEmbedResponse(EmbedResponse):
    modelVersion: str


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

    @app.post("/embed-room")
    def embed_room(
        body: Annotated[RoomQuery | RoomPassage, Field(discriminator="type")], request: Request
    ) -> RoomEmbedResponse:
        worker = request.app.state.embedder
        try:
            if isinstance(body, RoomQuery):
                vector = worker.embed(body.text, "query")
            else:
                vector = worker.embed_room_passage(body.title, body.propertyName, body.address, body.code, body.description)
        except EmbeddingInputError as error:
            raise HTTPException(status_code=422, detail=str(error)) from error
        return RoomEmbedResponse(dimension=DIMENSION, embedding=vector, modelVersion=ROOM_MODEL_VERSION)

    return app


app = create_app()


if __name__ == "__main__":
    import uvicorn

    uvicorn.run(app, host="127.0.0.1", port=int(os.getenv("EMBEDDING_PORT", "8001")), limit_concurrency=8)
