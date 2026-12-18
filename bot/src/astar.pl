% A* по клетчатому полю с учётом направления движения.
% Змейка не может развернуться на 180 градусов.
:- module(astar, [
    find_path/7,
    find_path_to_any/7,
    legal_moves/2,
    manhattan/3,
    direction_between/3,
    reachable_area/5
]).

:- use_module(library(heaps)).
:- use_module(library(assoc)).
:- use_module(library(ordsets)).
:- use_module(library(lists)).

legal_moves(up,    [up, left, right]).
legal_moves(down,  [down, left, right]).
legal_moves(left,  [left, up, down]).
legal_moves(right, [right, up, down]).

manhattan([X1, Y1], [X2, Y2], Distance) :-
    Distance is abs(X1 - X2) + abs(Y1 - Y2).

direction_between([X, Y], [NX, NY], Direction) :-
    ( NX =:= X, NY =:= Y - 1 -> Direction = up
    ; NX =:= X, NY =:= Y + 1 -> Direction = down
    ; NX =:= X - 1, NY =:= Y -> Direction = left
    ; NX =:= X + 1, NY =:= Y -> Direction = right
    ).

% find_path(+Start, +CurrentDirection, +Goal, +Blocked, +Width, +Height, -Path)
% Path не включает стартовую клетку, но включает цель.
find_path(Start, StartDirection, Goal, Blocked, Width, Height, Path) :-
    find_path_to_any(Start, StartDirection, [Goal], Blocked, Width, Height, Path).

% Поиск к ближайшей из нескольких целей за один запуск A*.
find_path_to_any([SX, SY], StartDirection, Goals0, Blocked0,
                 Width, Height, Path) :-
    integer(SX), integer(SY),
    memberchk(StartDirection, [up, down, left, right]),
    integer(Width), Width > 0, integer(Height), Height > 0,
    in_bounds(SX, SY, Width, Height),
    sort(Blocked0, Blocked),
    include(goal_in_bounds(Width, Height), Goals0, Goals1),
    exclude(goal_blocked(Blocked), Goals1, Goals2),
    sort(Goals2, Goals), Goals \= [],
    Start = state(SX, SY, StartDirection),
    empty_heap(Heap0),
    heuristic_to_goals([SX,SY], Goals, H0),
    add_to_heap(Heap0, H0-0, node(Start, 0), Heap1),
    empty_assoc(Best0), put_assoc(Start, Best0, 0, Best1),
    empty_assoc(Previous0),
    astar_loop(Heap1, Best1, Previous0, 1, Start, Goals,
               Blocked, Width, Height, ReversePath),
    reverse(ReversePath, Path).

goal_in_bounds(Width, Height, [X,Y]) :-
    integer(X), integer(Y), in_bounds(X,Y,Width,Height).

goal_blocked(Blocked, Goal) :- ord_memberchk(Goal, Blocked).

heuristic_to_goals(Point, Goals, Distance) :-
    findall(D, (member(Goal, Goals), manhattan(Point, Goal, D)), Distances),
    min_list(Distances, Distance).

astar_loop(Heap, Best, Previous, Counter, Start, Goals,
           Blocked, Width, Height, Path) :-
    get_from_heap(Heap, _Priority, node(State, G), HeapRest),
    ( get_assoc(State, Best, BestG), G =:= BestG
    -> State = state(X, Y, _Direction),
       ( memberchk([X,Y], Goals)
       -> reconstruct_reverse(State, Start, Previous, Path)
       ;  expand_state(State, G, Goals, Blocked, Width, Height,
                       HeapRest, Best, Previous, Counter,
                       HeapNext, BestNext, PreviousNext, CounterNext),
          astar_loop(HeapNext, BestNext, PreviousNext, CounterNext,
                     Start, Goals, Blocked, Width, Height, Path)
       )
    ;  astar_loop(HeapRest, Best, Previous, Counter, Start, Goals,
                  Blocked, Width, Height, Path)
    ).

expand_state(state(X, Y, Direction), G, Goals, Blocked, Width, Height,
             Heap0, Best0, Previous0, Counter0,
             Heap, Best, Previous, Counter) :-
    legal_moves(Direction, Directions),
    expand_directions(Directions, X, Y, G, Goals, Blocked, Width, Height,
                      state(X, Y, Direction), Heap0, Best0, Previous0, Counter0,
                      Heap, Best, Previous, Counter).

expand_directions([], _X, _Y, _G, _Goals, _Blocked, _Width, _Height, _Parent,
                   Heap, Best, Previous, Counter,
                   Heap, Best, Previous, Counter).
expand_directions([Direction|Rest], X, Y, G, Goals, Blocked, Width, Height,
                   Parent, Heap0, Best0, Previous0, Counter0,
                   Heap, Best, Previous, Counter) :-
    move(X, Y, Direction, NX, NY),
    ( in_bounds(NX, NY, Width, Height),
      \+ ord_memberchk([NX, NY], Blocked)
    -> NextG is G + 1,
       Next = state(NX, NY, Direction),
       ( get_assoc(Next, Best0, OldG), OldG =< NextG
       -> Heap1 = Heap0, Best1 = Best0, Previous1 = Previous0, Counter1 = Counter0
       ;  heuristic_to_goals([NX,NY], Goals, H),
          F is NextG + H,
          add_to_heap(Heap0, F-Counter0, node(Next, NextG), Heap1),
          put_assoc(Next, Best0, NextG, Best1),
          put_assoc(Next, Previous0, Parent, Previous1),
          Counter1 is Counter0 + 1
       )
    ;  Heap1 = Heap0, Best1 = Best0, Previous1 = Previous0, Counter1 = Counter0
    ),
    expand_directions(Rest, X, Y, G, Goals, Blocked, Width, Height,
                      Parent, Heap1, Best1, Previous1, Counter1,
                      Heap, Best, Previous, Counter).

reconstruct_reverse(State, State, _Previous, []) :- !.
reconstruct_reverse(State, Start, Previous, [Point|Rest]) :-
    State = state(X, Y, _),
    Point = [X, Y],
    get_assoc(State, Previous, Parent),
    reconstruct_reverse(Parent, Start, Previous, Rest).

move(X, Y, up, X, NY) :- NY is Y - 1.
move(X, Y, down, X, NY) :- NY is Y + 1.
move(X, Y, left, NX, Y) :- NX is X - 1.
move(X, Y, right, NX, Y) :- NX is X + 1.

in_bounds(X, Y, Width, Height) :-
    X >= 0, X < Width, Y >= 0, Y < Height.

% Оценка свободной области после предполагаемого первого хода.
% Blocked должен быть отсортированным списком координат (ordset).
reachable_area([SX, SY], Blocked0, Width, Height, Area) :-
    sort(Blocked0, Blocked),
    flood([[SX, SY]], [[SX, SY]], Blocked, Width, Height, Visited),
    length(Visited, Area).

flood([], Visited, _Blocked, _Width, _Height, Visited).
flood([[X,Y]|Queue], Visited0, Blocked, Width, Height, Visited) :-
    findall([NX,NY],
        ( neighbor(X, Y, NX, NY), in_bounds(NX, NY, Width, Height),
          \+ ord_memberchk([NX,NY], Blocked),
          \+ ord_memberchk([NX,NY], Visited0) ),
        New0),
    sort(New0, New),
    ord_union(Visited0, New, Visited1),
    append(Queue, New, Queue1),
    flood(Queue1, Visited1, Blocked, Width, Height, Visited).

neighbor(X,Y,X,NY) :- NY is Y-1.
neighbor(X,Y,X,NY) :- NY is Y+1.
neighbor(X,Y,NX,Y) :- NX is X-1.
neighbor(X,Y,NX,Y) :- NX is X+1.
