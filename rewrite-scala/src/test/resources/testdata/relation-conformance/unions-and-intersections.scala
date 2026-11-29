// cells: Union types
// cells: Intersection types
trait Readable:
  def read(): String
trait Writable:
  def write(s: String): Unit

object Probe:
  val union: String | Int = ""
  val intersection: Readable & Writable = new Readable with Writable:
    def read() = ""
    def write(s: String) = ()
  val onlyReadable: Readable = intersection
  val aString: String = ""
