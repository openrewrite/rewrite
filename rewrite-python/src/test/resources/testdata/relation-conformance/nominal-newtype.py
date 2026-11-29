# cells: A new nominal type over a representation
# cells: Annotations that change a type
from typing import Annotated, NewType, Final

UserId = NewType("UserId", str)

user_id: UserId = UserId("")
plain: str = ""
annotated: Annotated[str, "meta"] = ""
constant: Final[int] = 1
an_int: int = 1
