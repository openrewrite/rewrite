from __future__ import annotations

from dataclasses import dataclass, replace
from typing import TYPE_CHECKING
from rewrite.utils import lst_dataclass
from uuid import UUID

from rewrite import Marker
from rewrite.java.support_types import Space

if TYPE_CHECKING:
    from rewrite.java.tree import Annotation


@lst_dataclass
class Semicolon(Marker):
    _id: int | UUID


@lst_dataclass
class TrailingComma(Marker):
    _id: int | UUID

    _suffix: Space

    @property
    def suffix(self) -> Space:
        return self._suffix


@lst_dataclass
class DimensionAnnotations(Marker):
    """The annotations in front of an array's brackets that aren't part of a type, as in ``new int @A [2]`` in Java."""
    _id: int | UUID

    _annotations: list[Annotation]

    @property
    def annotations(self) -> list[Annotation]:
        return self._annotations


@lst_dataclass
class OmitParentheses(Marker):
    _id: int | UUID

