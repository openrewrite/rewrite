// cells: Higher-kinded types
// cells: Type parameters outside class or method
trait Functor[F[_]]:
  def map[A, B](fa: F[A])(f: A => B): F[B]

type Id[A] = A

object Probe:
  val listFunctor: Functor[List] = new Functor[List]:
    def map[A, B](fa: List[A])(f: A => B): List[B] = fa.map(f)
  val identity: Id[Int] = 1
  val anInt: Int = 1
  val aList: List[Int] = Nil
