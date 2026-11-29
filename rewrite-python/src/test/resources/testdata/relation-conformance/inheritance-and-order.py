# cells: Promoted and inherited members
# cells: Member-resolution order
# cells: Cyclic satisfaction read as inheritance
class Base:
    held: object = 1

class Left(Base):
    held: str = ""

class Right(Base):
    held: int = 1

class Diamond(Left, Right): pass

base: Base = Base()
left: Left = Left()
diamond: Diamond = Diamond()
a_str: str = ""
