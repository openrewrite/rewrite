# cells: Function-type assignability
# cells: Signature coloring
# cells: Default and optional parameters
# cells: Functions belonging to no type
from typing import Awaitable, Callable

unary: Callable[[str], int] = lambda s: 1
nullary: Callable[[], int] = lambda: 1
differing: Callable[[int], int] = lambda n: 1
asynchronous: Callable[[str], Awaitable[int]] = None  # type: ignore[assignment]

def free(value: int) -> int: return value

reference: Callable[[int], int] = free
a_str: str = ""
an_int: int = 1
