% Текущее состояние Snake Arena в базе фактов Prolog.
% state_update заменяет предыдущий снимок целиком, а не дополняет его.
:- module(world, [
    reset_world/0, update_world/1,
    config/1, size/2, me/1,
    server_time_ms/1, tick/1, phase/1, round_remaining_ms/1,
    player_info/6, player_status/2, score/2,
    snake/3, body/4, food/2,
    join_retry_after/1, last_result/1
]).

:- use_module(library(lists)).

:- dynamic config/1, size/2, me/1.
:- dynamic server_time_ms/1, tick/1, phase/1, round_remaining_ms/1.
:- dynamic player_info/6, player_status/2, score/2.
:- dynamic snake/3, body/4, food/2.
:- dynamic join_retry_after/1, last_result/1.

reset_world :-
    with_mutex(world_snapshot,
        ( retractall(config(_)), retractall(size(_, _)), retractall(me(_)),
          clear_snapshot_facts )).

% Конфигурация приходит в hello ДО первого state_update. Это позволяет
% знать размеры поля ещё до допуска бота на арену.
update_world(hello(_Version, Config)) :-
    get_dict(width, Config, Width),
    get_dict(height, Config, Height),
    with_mutex(world_snapshot,
        ( retractall(config(_)), retractall(size(_, _)),
          assertz(config(Config)), assertz(size(Width, Height)) )).

update_world(welcome(_Version, Id, Width, Height)) :-
    with_mutex(world_snapshot,
        ( retractall(me(_)), retractall(size(_, _)),
          assertz(me(Id)), assertz(size(Width, Height)) )).

update_world(state_update(ServerTime, Tick, Phase, Remaining,
                          Players, Snakes, Food, Scores, Self, Retry, LastResult)) :-
    % Подготовка фактов до очистки базы: некорректный терм не оставит
    % частично обновлённый мир.
    validate_snapshot_bounds(Snakes, Food),
    snapshot_facts(Players, Snakes, Food, Scores, Facts),
    with_mutex(world_snapshot,
        ( clear_snapshot_facts,
          assertz(server_time_ms(ServerTime)),
          assertz(tick(Tick)),
          assertz(phase(Phase)),
          assertz(round_remaining_ms(Remaining)),
          ( Self == none -> true ; assertz(me(Self)) ),
          assertz(join_retry_after(Retry)),
          assertz(last_result(LastResult)),
          maplist(assert_snapshot_fact, Facts) )).

% Обновляет только те факты, которые принадлежат конкретному снимку.
% Конфигурация и размер поля сохраняются между снимками.
clear_snapshot_facts :-
    retractall(server_time_ms(_)),
    retractall(tick(_)),
    retractall(phase(_)),
    retractall(round_remaining_ms(_)),
    retractall(player_info(_, _, _, _, _, _)),
    retractall(player_status(_, _)),
    retractall(score(_, _)),
    retractall(snake(_, _, _)),
    retractall(body(_, _, _, _)),
    retractall(food(_, _)),
    retractall(me(_)),
    retractall(join_retry_after(_)),
    retractall(last_result(_)).

% Координаты проверяются по config из hello. Если модуль тестируется
% изолированно без hello, остаётся структурная проверка parser.pl.
validate_snapshot_bounds(Snakes, Food) :-
    ( size(Width, Height)
    -> maplist(snake_in_bounds(Width, Height), Snakes),
       maplist(point_in_bounds(Width, Height), Food)
    ;  true
    ).

snake_in_bounds(Width, Height, snake(_Id, _Direction, _Alive, Body)) :-
    maplist(point_in_bounds(Width, Height), Body).

point_in_bounds(Width, Height, [X, Y]) :-
    integer(X), integer(Y), X >= 0, X < Width, Y >= 0, Y < Height.

snapshot_facts(Players, Snakes, Food, Scores, Facts) :-
    maplist(player_fact_list, Players, PlayerFactLists),
    append(PlayerFactLists, PlayerFacts),
    maplist(snake_fact_list, Snakes, SnakeFactLists),
    append(SnakeFactLists, SnakeFacts),
    maplist(food_fact, Food, FoodFacts),
    maplist(score_fact, Scores, ScoreFacts),
    append([PlayerFacts, SnakeFacts, FoodFacts, ScoreFacts], Facts).

player_fact_list(player(Id, Name, Kind, Status, Ready, SpawnRemaining),
                 [player_info(Id, Name, Kind, Status, Ready, SpawnRemaining),
                  player_status(Id, Status)]).

snake_fact_list(snake(Id, Direction, Alive, Cells),
                [snake(Id, Direction, Alive)|BodyFacts]) :-
    body_facts(Id, Cells, 0, BodyFacts).

body_facts(_, [], _, []).
body_facts(Id, [[X, Y]|Rest], Index,
          [body(Id, Index, X, Y)|Facts]) :-
    NextIndex is Index + 1,
    body_facts(Id, Rest, NextIndex, Facts).

food_fact([X, Y], food(X, Y)).
score_fact(Id-Value, score(Id, Value)).

assert_snapshot_fact(Fact) :- assertz(Fact).
