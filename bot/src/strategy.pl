% Тактика бота: A* к еде, проверка первого шага и поиск безопасной
% альтернативы по площади достижимого пространства.
:- module(strategy, [choose_command/2, reset_strategy/0, notify_error/1]).

:- use_module(world).
:- use_module(astar).
:- use_module(library(lists)).
:- use_module(library(ordsets)).

:- dynamic respawn_pending/0.

reset_strategy :- retractall(respawn_pending).

% not_alive не сбрасывает флаг: иначе бот повторно отправляет respawn
% на каждом обновлении состояния до получения подтверждения от сервера.
notify_error(Code) :-
    ( memberchk(Code, [join_cooldown, not_playing,
                       phase_expired, spawn_cancelled])
    -> retractall(respawn_pending)
    ;  true
    ).

% Никаких поворотов вне игры. Мёртвый бот сам запрашивает повторный вход:
% в playing это respawn, в intermission — готовность к следующему раунду.
choose_command(_Snapshot, Decision) :-
    ( \+ world:phase(playing), \+ world:phase(intermission) ), !,
    Decision = none.
choose_command(_Snapshot, Decision) :-
    \+ world:me(_), !,
    Decision = none.
choose_command(_Snapshot, command("respawn", Reason)) :-
    world:me(Id), world:player_status(Id, dead),
    world:join_retry_after(0),
    \+ respawn_pending,
    world:phase(Phase), memberchk(Phase, [playing, intermission]),
    assertz(respawn_pending),
    ( Phase == playing
    -> Reason = "automatic respawn after death"
    ;  Reason = "ready for the next round"
    ), !.
choose_command(_Snapshot, none) :-
    world:me(Id), world:player_status(Id, Status),
    memberchk(Status, [alive, spawning, ready]),
    retractall(respawn_pending),
    ( Status \== alive ; world:phase(intermission) ), !.
choose_command(_Snapshot, Decision) :-
    world:me(Id),
    world:snake(Id, CurrentDirection, true),
    world:body(Id, 0, X, Y),
    world:size(Width, Height),
    blocked_cells(Id, Blocked),
    path_blocked_cells(Id, Blocked, PathBlocked),
    ( best_food_path([X,Y], CurrentDirection, PathBlocked, Width, Height, Path)
    -> Path = [Next|_],
       astar:direction_between([X,Y], Next, Direction),
       command_if_turn(Direction, CurrentDirection, "A* route to food", Decision)
    ;  fallback_direction(Id, [X,Y], CurrentDirection, Blocked,
                           Width, Height, Direction)
    -> command_if_turn(Direction, CurrentDirection,
                       "safe move with maximum reachable area", Decision)
    ;  Decision = none
    ), !.
choose_command(_Snapshot, none).

command_if_turn(Direction, CurrentDirection, _Reason, none) :-
    Direction == CurrentDirection, !.
command_if_turn(Direction, _CurrentDirection, Reason, command(Text, Reason)) :-
    direction_text(Direction, Text).

% Один A* ищет кратчайший путь к любой доступной еде.
best_food_path(Start, Direction, Blocked, Width, Height, Path) :-
    findall([FX,FY], world:food(FX,FY), FoodGoals),
    FoodGoals \= [],
    astar:find_path_to_any(Start, Direction, FoodGoals, Blocked,
                           Width, Height, Path),
    Path = [First|_],
    astar:direction_between(Start, First, FirstDirection),
    safe_first_step(First, FirstDirection).

% Все сегменты всех змеек считаются занятыми. Сервер не публикует запас
% роста, поэтому нельзя надёжно знать, освободится ли хвост на следующем тике.
blocked_cells(_MyId, Blocked) :-
    findall([X,Y], world:body(_,_,X,Y), Raw),
    sort(Raw, Blocked).

% Для планирования дополнительно исключаем клетки, куда соперники могут
% попасть следующим тиком (прямо или после одного поворота).
path_blocked_cells(MyId, Occupied, Blocked) :-
    findall([NX,NY],
        ( world:snake(EnemyId, EnemyDirection, true), EnemyId \== MyId,
          world:body(EnemyId, 0, EX, EY),
          astar:legal_moves(EnemyDirection, Directions),
          member(Direction, Directions),
          next_cell(EX,EY,Direction,NX,NY),
          world:size(W,H), NX >= 0, NX < W, NY >= 0, NY < H
        ), Threats0),
