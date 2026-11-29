# cells: Nominal vs structural identity
# cells: Declared vs computed satisfaction
# cells: Structural members
# cells: Anonymous type identity
from typing import Protocol

class Readable(Protocol):
    def read(self) -> str: ...

class AlsoReadable(Protocol):
    def read(self) -> str: ...

class Concrete:
    def read(self) -> str: return ""

readable: Readable = Concrete()
also_readable: AlsoReadable = Concrete()
concrete: Concrete = Concrete()
